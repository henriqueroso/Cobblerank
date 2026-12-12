package cobblerank

import com.cobblemon.mod.common.Cobblemon
import com.cobblemon.mod.common.api.battles.model.actor.ActorType
import com.cobblemon.mod.common.api.battles.model.actor.BattleActor
import com.cobblemon.mod.common.api.events.CobblemonEvents
import com.cobblemon.mod.common.api.pokedex.PokedexEntryProgress
import com.cobblemon.mod.common.battles.actor.PlayerBattleActor
import com.cobblemon.mod.common.battles.actor.PokemonBattleActor
import com.cobblemon.mod.common.pokemon.Pokemon
import com.google.gson.GsonBuilder
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.io.path.*

object CobbleRank : ModInitializer {
    private val log = LoggerFactory.getLogger("cobblerank")
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    // serializeNulls: todo evento tem as mesmas colunas (exigido pelo envio em lote do Supabase)
    private val gson = GsonBuilder().serializeNulls().create()
    private val config = Properties()
    private val insigniasVistas = ConcurrentHashMap.newKeySet<String>()

    /** Um único thread cuida de rede e arquivos: a thread do servidor nunca espera o banco. */
    private val fila = Executors.newSingleThreadExecutor { r -> Thread(r, "cobblerank-envio").apply { isDaemon = true } }

    /** jogador|especie -> conhecimento da espécie antes da mudança na Pokédex (preenchido no PRE, lido no POST). */
    private val dexAntes = ConcurrentHashMap<String, PokedexEntryProgress>()

    /** jogador|especie -> momento em que a espécie virou "capturada" na Pokédex (para marcar a captura como primeira vez). */
    private val novasNaDex = ConcurrentHashMap<String, Long>()

    /** pokemon_uuid -> espécie/nível antes de evoluir (preenchido ao aceitar a evolução, lido ao completar). */
    private val antesEvoluir = ConcurrentHashMap<UUID, Pair<String, Int>>()

    private var ticks = 0
    private var server: MinecraftServer? = null

    private val gameDir get() = FabricLoader.getInstance().gameDir
    private val arquivoInsignias get() = gameDir.resolve("cobblerank-insignias.txt")
    private val arquivoPendentes get() = gameDir.resolve("cobblerank-pendentes.txt")
    private val marcadoresRaid by lazy {
        (config.getProperty("raid_marcadores") ?: "raid").split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    }

    override fun onInitialize() {
        val file = FabricLoader.getInstance().configDir.resolve("cobblerank.properties")
        if (!file.exists()) file.writeText(
            "# URL do projeto Supabase, ex: https://abcd.supabase.co\nurl=\n" +
            "# Chave secret (sb_secret_...) ou service_role\nchave=\n" +
            "# Palavras que identificam uma batalha de Raid Den (separadas por virgula)\nraid_marcadores=raid\n"
        )
        file.reader().use { config.load(it) }
        if (arquivoInsignias.exists()) insigniasVistas.addAll(arquivoInsignias.readLines())

        ServerLifecycleEvents.SERVER_STARTED.register { server = it }
        ServerLifecycleEvents.SERVER_STOPPING.register { server = null }

        registrarCapturas()
        registrarEvolucoes()
        registrarPokedex()
        registrarBatalhas()

        // Insígnias (a cada 2 s) e reenvio de eventos pendentes (a cada 60 s)
        ServerTickEvents.END_SERVER_TICK.register { srv ->
            ticks++
            if (ticks % 40 == 0) {
                try { srv.playerList.players.forEach { conferirInsignias(it) } }
                catch (ex: Exception) { log.error("Erro ao conferir insignias", ex) }
            }
            if (ticks % 1200 == 0) fila.execute { reenviarPendentes() }
        }
        log.info("CobbleRank ativo")
    }

    // ======================================================================
    // Capturas
    // ======================================================================
    private fun registrarCapturas() {
        CobblemonEvents.POKEMON_CAPTURED.subscribe { e ->
            try {
                val pokemon = e.pokemon
                val player = e.player
                val chave = "${player.uuid}|${pokemon.species.resourceIdentifier}"

                // "Primeira vez" = a espécie ainda não estava como capturada na Pokédex do jogador.
                // A Pokédex pode ser atualizada antes ou depois deste evento, então olhamos os dois lados.
                val conhecimento = runCatching {
                    Cobblemon.playerDataManager.getPokedexData(player).getKnowledgeForSpecies(pokemon.species.resourceIdentifier)
                }.getOrNull()
                val acabouDeEntrar = novasNaDex.remove(chave)?.let { System.currentTimeMillis() - it < 30_000 } ?: false
                val primeiraVez = acabouDeEntrar || (conhecimento != null && conhecimento != PokedexEntryProgress.OWNED)

                val detalhes = infoPokemon(pokemon) + mapOf(
                    "pokebola" to runCatching { e.pokeBallEntity.pokeBall.name.toString() }.getOrNull(),
                    "pokedex_antes" to conhecimento?.name?.lowercase()
                ) + localizacao(player)

                send(player.uuid, player.gameProfile.name, "captura",
                    pokemon = pokemon.species.name, nivel = pokemon.level, shiny = pokemon.shiny,
                    categoria = categoria(pokemon), dex = pokemon.species.nationalPokedexNumber,
                    primeiraVez = primeiraVez, detalhes = detalhes)
            } catch (ex: Exception) {
                log.error("Erro ao registrar captura", ex)
            }
        }
    }

    // ======================================================================
    // Evoluções
    // ======================================================================
    private fun registrarEvolucoes() {
        CobblemonEvents.EVOLUTION_ACCEPTED.subscribe { e ->
            try { antesEvoluir[e.pokemon.uuid] = e.pokemon.species.name to e.pokemon.level }
            catch (ex: Exception) { log.error("Erro ao ler evolucao (antes)", ex) }
        }
        CobblemonEvents.EVOLUTION_COMPLETE.subscribe { e ->
            try {
                val pokemon = e.pokemon
                val antes = antesEvoluir.remove(pokemon.uuid)
                val player = pokemon.getOwnerPlayer() ?: return@subscribe
                val detalhes = infoPokemon(pokemon) + mapOf(
                    "evoluiu_de" to antes?.first,
                    "nivel_antes" to antes?.second,
                    "evoluiu_para" to pokemon.species.name,
                    "evolucao_id" to runCatching { e.evolution.id }.getOrNull()
                ) + localizacao(player)

                send(player.uuid, player.gameProfile.name, "evolucao",
                    pokemon = pokemon.species.name, nivel = pokemon.level, shiny = pokemon.shiny,
                    oponente = antes?.first, categoria = categoria(pokemon),
                    dex = pokemon.species.nationalPokedexNumber, detalhes = detalhes)
            } catch (ex: Exception) {
                log.error("Erro ao registrar evolucao", ex)
            }
        }
    }

    // ======================================================================
    // Pokédex: cada espécie nova vista / capturada
    // ======================================================================
    private fun registrarPokedex() {
        CobblemonEvents.POKEDEX_DATA_CHANGED_PRE.subscribe { e ->
            try {
                val especie = e.record.speciesDexRecord
                dexAntes["${e.playerUUID}|${especie.id}"] = especie.getKnowledge()
            } catch (ex: Exception) {
                log.error("Erro ao ler Pokedex (pre)", ex)
            }
        }
        CobblemonEvents.POKEDEX_DATA_CHANGED_POST.subscribe { e ->
            try {
                val especieDex = e.record.speciesDexRecord
                val chave = "${e.playerUUID}|${especieDex.id}"
                val antes = dexAntes.remove(chave) ?: PokedexEntryProgress.UNREGISTERED
                val depois = especieDex.getKnowledge()
                if (depois.ordinal <= antes.ordinal) return@subscribe // nada novo para a espécie

                if (depois == PokedexEntryProgress.OWNED) novasNaDex[chave] = System.currentTimeMillis()

                val especie = runCatching {
                    com.cobblemon.mod.common.api.pokemon.PokemonSpecies.getByIdentifier(especieDex.id)
                }.getOrNull()
                val pokemonFonte = runCatching { e.dataSource?.pokemon }.getOrNull()
                val player = server?.playerList?.getPlayer(e.playerUUID)
                val nome = player?.gameProfile?.name ?: pokemonFonte?.getOwnerPlayer()?.gameProfile?.name ?: return@subscribe

                val manager = e.pokedexManager
                val totais = runCatching {
                    val registros = manager.speciesRecords.values
                    mapOf(
                        "total_vistos" to registros.count { it.hasAtLeast(PokedexEntryProgress.SEEN) },
                        "total_capturados" to registros.count { it.hasAtLeast(PokedexEntryProgress.OWNED) }
                    )
                }.getOrDefault(emptyMap())

                val detalhes = linkedMapOf<String, Any?>(
                    "especie_id" to especieDex.id.toString(),
                    "forma" to e.record.formName,
                    "antes" to antes.name.lowercase(),
                    "depois" to depois.name.lowercase(),
                    "shiny" to pokemonFonte?.shiny
                ) + totais + (player?.let { localizacao(it) } ?: emptyMap())

                send(e.playerUUID, nome,
                    if (depois == PokedexEntryProgress.OWNED) "pokedex_capturado" else "pokedex_visto",
                    pokemon = especie?.name ?: especieDex.id.path,
                    dex = especie?.nationalPokedexNumber,
                    categoria = especie?.let { categoriaLabels(it.labels) },
                    shiny = pokemonFonte?.shiny ?: false,
                    detalhes = detalhes)
            } catch (ex: Exception) {
                log.error("Erro ao registrar Pokedex", ex)
            }
        }
    }

    // ======================================================================
    // Batalhas: vitórias e derrotas (NPC, PvP, selvagem, Raid)
    // ======================================================================
    private fun registrarBatalhas() {
        CobblemonEvents.BATTLE_VICTORY.subscribe { e ->
            try {
                if (e.wasWildCapture) return@subscribe
                val raid = ehRaid(e.battle.actors.toList())

                for ((lado, oposto, prefixo) in listOf(
                    Triple(e.winners, e.losers, "vitoria"),
                    Triple(e.losers, e.winners, "derrota")
                )) {
                    val tipoOponente = when {
                        raid -> "raid"
                        oposto.any { it.type == ActorType.PLAYER } -> "pvp"
                        oposto.any { it.type == ActorType.WILD } -> "selvagem"
                        else -> "npc"
                    }
                    val oponentes = oposto.joinToString { it.getName().string }
                    val equipeOponente = oposto.flatMap { a -> a.pokemonList.map { resumo(it.originalPokemon, it.health) } }
                    // Pokémon principal do oponente (útil para selvagem/raid)
                    val principal = oposto.flatMap { it.pokemonList }.firstOrNull()?.originalPokemon

                    lado.filterIsInstance<PlayerBattleActor>().forEach { a ->
                        val jogador = a.entity
                        val detalhes = linkedMapOf<String, Any?>(
                            "batalha_id" to e.battle.battleId.toString(),
                            "formato" to runCatching { e.battle.format.toString() }.getOrNull(),
                            "turnos" to runCatching { e.battle.turn }.getOrNull(),
                            "tipo_oponente" to tipoOponente,
                            "oponentes_uuid" to oposto.map { it.uuid.toString() },
                            "equipe_propria" to a.pokemonList.map { resumo(it.originalPokemon, it.health) },
                            "equipe_oponente" to equipeOponente
                        )
                        if (jogador != null) detalhes.putAll(localizacao(jogador))
                        send(a.uuid, a.getName().string, "${prefixo}_$tipoOponente",
                            oponente = oponentes,
                            pokemon = if (tipoOponente == "selvagem" || tipoOponente == "raid") principal?.species?.name else null,
                            nivel = if (tipoOponente == "selvagem" || tipoOponente == "raid") principal?.level else null,
                            shiny = if (tipoOponente == "selvagem" || tipoOponente == "raid") principal?.shiny ?: false else false,
                            categoria = principal?.takeIf { tipoOponente == "selvagem" || tipoOponente == "raid" }?.let { categoria(it) },
                            dex = principal?.takeIf { tipoOponente == "selvagem" || tipoOponente == "raid" }?.species?.nationalPokedexNumber,
                            detalhes = detalhes)
                    }
                }
            } catch (ex: Exception) {
                log.error("Erro ao registrar batalha", ex)
            }
        }
    }

    /**
     * Batalhas de Raid Den vêm de outro mod, então identificamos pelos rastros que ele deixa:
     * nome da classe do ator, tags da entidade, aspects ou dados persistentes do Pokémon chefe.
     * As palavras procuradas ficam em "raid_marcadores" no cobblerank.properties.
     */
    private fun ehRaid(atores: List<BattleActor>): Boolean = atores.any { ator ->
        if (ator is PlayerBattleActor) return@any false
        val pistas = mutableListOf(ator.javaClass.name)
        if (ator is PokemonBattleActor) {
            runCatching { ator.entity?.tags?.let { pistas.addAll(it) } }
        }
        ator.pokemonList.forEach { bp ->
            val p = bp.originalPokemon
            pistas.addAll(p.aspects)
            runCatching { pistas.addAll(p.persistentData.allKeys) }
            runCatching { p.entity?.tags?.let { pistas.addAll(it) } }
        }
        pistas.any { pista -> marcadoresRaid.any { pista.lowercase().contains(it) } }
    }

    // ======================================================================
    // Insígnias: confere o inventário
    // ======================================================================
    private fun conferirInsignias(player: ServerPlayer) {
        val inv = player.inventory
        for (i in 0 until inv.containerSize) {
            val stack = inv.getItem(i)
            if (stack.isEmpty) continue
            val id = BuiltInRegistries.ITEM.getKey(stack.item)
            if (id.namespace != "cobbleversebadges") continue
            val ehInsignia = id.path.endsWith("_badge")
            if (!ehInsignia && !id.path.endsWith("_league_trophy")) continue
            val chave = "${player.uuid}|${id.path}"
            if (!insigniasVistas.add(chave)) continue
            fila.execute { append(arquivoInsignias, chave) }

            val partes = id.path.removeSuffix("_badge").removeSuffix("_league_trophy").split("_", limit = 2)
            val detalhes = linkedMapOf<String, Any?>(
                "item" to id.toString(),
                "nome_item" to stack.hoverName.string,
                "regiao" to partes.first(),
                "ginasio" to partes.getOrNull(1),
                "tipo_item" to if (ehInsignia) "insignia" else "trofeu",
                "total_insignias_jogador" to insigniasVistas.count { it.startsWith("${player.uuid}|") && it.endsWith("_badge") }
            ) + localizacao(player)
            send(player.uuid, player.gameProfile.name, "insignia",
                insignia = id.path, categoria = partes.first(), detalhes = detalhes)
        }
    }

    // ======================================================================
    // Auxiliares
    // ======================================================================
    private fun categoriaLabels(labels: Collection<String>): String? = when {
        "mythical" in labels -> "mitico"
        "legendary" in labels -> "lendario"
        "ultra_beast" in labels -> "ultraente"
        else -> null
    }

    private fun categoria(p: Pokemon) = categoriaLabels(p.species.labels + p.form.labels)

    private fun resumo(p: Pokemon, hp: Int? = null): Map<String, Any?> = linkedMapOf(
        "especie" to p.species.name,
        "dex" to p.species.nationalPokedexNumber,
        "forma" to p.form.name,
        "nivel" to p.level,
        "shiny" to p.shiny,
        "hp_final" to hp
    )

    private fun infoPokemon(p: Pokemon): Map<String, Any?> = linkedMapOf(
        "pokemon_uuid" to p.uuid.toString(),
        "forma" to p.form.name,
        "natureza" to p.nature.name.path,
        "habilidade" to p.ability.name,
        "genero" to p.gender.name,
        "aspectos" to p.aspects.toList(),
        "tipos" to p.types.map { it.name },
        "ivs" to runCatching { p.ivs.associate { it.key.showdownId to it.value } }.getOrNull(),
        "golpes" to runCatching { p.moveSet.getMoves().map { it.name } }.getOrNull(),
        "tera" to runCatching { p.teraType.showdownId() }.getOrNull()
    )

    private fun localizacao(p: ServerPlayer): Map<String, Any?> = linkedMapOf(
        "dimensao" to p.level().dimension().location().toString(),
        "bioma" to runCatching { p.level().getBiome(p.blockPosition()).unwrapKey().orElse(null)?.location()?.toString() }.getOrNull(),
        "x" to p.blockX, "y" to p.blockY, "z" to p.blockZ
    )

    private fun append(path: Path, linha: String) {
        try {
            Files.writeString(path, linha + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        } catch (ex: Exception) {
            log.error("Falha ao gravar $path", ex)
        }
    }

    private fun send(uuid: UUID, jogador: String, tipo: String, pokemon: String? = null,
                     nivel: Int? = null, shiny: Boolean = false, oponente: String? = null,
                     categoria: String? = null, insignia: String? = null, dex: Int? = null,
                     primeiraVez: Boolean? = null, detalhes: Map<String, Any?>? = null) {
        val body = gson.toJson(mapOf(
            "evento_id" to UUID.randomUUID().toString(),
            "criado_em" to Instant.now().toString(), "jogador_uuid" to uuid.toString(), "jogador" to jogador,
            "tipo" to tipo, "pokemon" to pokemon, "nivel" to nivel, "shiny" to shiny,
            "oponente" to oponente, "categoria" to categoria, "insignia" to insignia, "dex" to dex,
            "primeira_vez" to primeiraVez, "detalhes" to detalhes))
        fila.execute { enviar(body) }
    }

    private fun configurado() = !config.getProperty("url").isNullOrBlank() && !config.getProperty("chave").isNullOrBlank()

    private fun requisicao(json: String): HttpRequest {
        val chave = config.getProperty("chave").trim()
        val b = HttpRequest.newBuilder(URI.create(config.getProperty("url").trim().trimEnd('/') + "/rest/v1/eventos?on_conflict=evento_id"))
            .timeout(Duration.ofSeconds(15))
            .header("apikey", chave)
            .header("Content-Type", "application/json")
            .header("Prefer", "resolution=ignore-duplicates,return=minimal")
        if (chave.startsWith("eyJ")) b.header("Authorization", "Bearer $chave") // chave service_role antiga (JWT)
        return b.POST(HttpRequest.BodyPublishers.ofString(json)).build()
    }

    /** Roda na thread "cobblerank-envio". Se falhar, guarda em disco para reenviar depois. */
    private fun enviar(body: String) {
        if (!configurado()) { append(arquivoPendentes, body); return }
        try {
            val r = http.send(requisicao(body), HttpResponse.BodyHandlers.ofString())
            when {
                r.statusCode() < 300 -> {}
                r.statusCode() in 400..499 && r.statusCode() != 408 && r.statusCode() != 429 ->
                    log.error("Banco recusou (${r.statusCode()}): ${r.body()} | evento: $body")
                else -> { log.warn("Banco indisponivel (${r.statusCode()}), evento guardado para reenvio"); append(arquivoPendentes, body) }
            }
        } catch (ex: Exception) {
            log.warn("Falha de rede ao enviar evento, guardado para reenvio: ${ex.message}")
            append(arquivoPendentes, body)
        }
    }

    /** Reenvia em lote (até 500 por vez) o que ficou pendente. Roda na thread "cobblerank-envio". */
    private fun reenviarPendentes() {
        if (!configurado() || !arquivoPendentes.exists()) return
        val linhas = try { arquivoPendentes.readLines().filter { it.isNotBlank() } } catch (ex: Exception) { return }
        if (linhas.isEmpty()) return
        val restantes = linhas.toMutableList()
        for (lote in linhas.chunked(500)) {
            try {
                val r = http.send(requisicao("[" + lote.joinToString(",") + "]"), HttpResponse.BodyHandlers.ofString())
                val c = r.statusCode()
                if (c in 400..499 && c != 408 && c != 429) {
                    // Algum evento do lote é inválido: manda um por um e descarta só os recusados
                    log.warn("Lote recusado ($c): ${r.body()} - tentando individualmente")
                    for (linha in lote) {
                        val ri = http.send(requisicao(linha), HttpResponse.BodyHandlers.ofString())
                        if (ri.statusCode() >= 500 || ri.statusCode() == 408 || ri.statusCode() == 429) return salvar(restantes, linhas.size)
                        if (ri.statusCode() >= 300) log.error("Evento descartado (${ri.statusCode()}): ${ri.body()} | $linha")
                        restantes.removeAt(0)
                    }
                    continue
                }
                if (c >= 300) { log.warn("Reenvio falhou ($c): ${r.body()}"); break }
                restantes.subList(0, lote.size).clear()
            } catch (ex: Exception) {
                log.warn("Reenvio falhou: ${ex.message}"); break
            }
        }
        salvar(restantes, linhas.size)
    }

    private fun salvar(restantes: List<String>, total: Int) {
        arquivoPendentes.writeText(if (restantes.isEmpty()) "" else restantes.joinToString("\n", postfix = "\n"))
        if (restantes.size < total) log.info("Reenviados ${total - restantes.size} eventos pendentes")
    }
}
