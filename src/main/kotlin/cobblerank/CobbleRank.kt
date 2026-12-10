package cobblerank

import com.cobblemon.mod.common.api.battles.model.actor.ActorType
import com.cobblemon.mod.common.api.events.CobblemonEvents
import com.cobblemon.mod.common.battles.actor.PlayerBattleActor
import com.google.gson.Gson
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.server.level.ServerPlayer
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.Properties
import kotlin.io.path.*

object CobbleRank : ModInitializer {
    private val log = LoggerFactory.getLogger("cobblerank")
    private val http = HttpClient.newHttpClient()
    private val config = Properties()
    private val insigniasVistas = mutableSetOf<String>()
    private var ticks = 0

    private val arquivoInsignias get() = FabricLoader.getInstance().gameDir.resolve("cobblerank-insignias.txt")

    override fun onInitialize() {
        val file = FabricLoader.getInstance().configDir.resolve("cobblerank.properties")
        if (!file.exists()) file.writeText("url=\nchave=\n")
        file.reader().use { config.load(it) }
        if (arquivoInsignias.exists()) insigniasVistas.addAll(arquivoInsignias.readLines())

        CobblemonEvents.POKEMON_CAPTURED.subscribe { e ->
            try {
                val labels = e.pokemon.species.labels + e.pokemon.form.labels
                val categoria = when {
                    "mythical" in labels -> "mitico"
                    "legendary" in labels -> "lendario"
                    "ultra_beast" in labels -> "ultraente"
                    else -> null
                }
                send(e.player.uuid.toString(), e.player.gameProfile.name, "captura",
                    pokemon = e.pokemon.species.name, nivel = e.pokemon.level,
                    shiny = e.pokemon.shiny, categoria = categoria)
            } catch (ex: Exception) {
                log.error("Erro ao registrar captura", ex)
            }
        }

        CobblemonEvents.BATTLE_VICTORY.subscribe { e ->
            try {
                if (e.wasWildCapture) return@subscribe
                val tipo = when {
                    e.losers.any { it.type == ActorType.PLAYER } -> "vitoria_pvp"
                    e.losers.any { it.type == ActorType.WILD } -> "vitoria_selvagem"
                    else -> "vitoria_npc"
                }
                val oponente = e.losers.joinToString { it.getName().string }
                e.winners.filterIsInstance<PlayerBattleActor>().forEach {
                    send(it.uuid.toString(), it.getName().string, tipo, oponente = oponente)
                }
            } catch (ex: Exception) {
                log.error("Erro ao registrar batalha", ex)
            }
        }

        // Insignias: a cada 2 segundos confere o inventario de cada jogador
        ServerTickEvents.END_SERVER_TICK.register { server ->
            if (++ticks % 40 != 0) return@register
            try {
                server.playerList.players.forEach { conferirInsignias(it) }
            } catch (ex: Exception) {
                log.error("Erro ao conferir insignias", ex)
            }
        }
        log.info("CobbleRank ativo")
    }

    private fun conferirInsignias(player: ServerPlayer) {
        val inv = player.inventory
        for (i in 0 until inv.containerSize) {
            val stack = inv.getItem(i)
            if (stack.isEmpty) continue
            val id = BuiltInRegistries.ITEM.getKey(stack.item)
            if (id.namespace != "cobbleversebadges") continue
            if (!id.path.endsWith("_badge") && !id.path.endsWith("_league_trophy")) continue
            val chave = "${player.uuid}|${id.path}"
            if (!insigniasVistas.add(chave)) continue
            Files.writeString(arquivoInsignias, chave + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
            send(player.uuid.toString(), player.gameProfile.name, "insignia", insignia = id.path)
        }
    }

    private fun send(uuid: String, jogador: String, tipo: String, pokemon: String? = null,
                     nivel: Int? = null, shiny: Boolean = false, oponente: String? = null,
                     categoria: String? = null, insignia: String? = null) {
        val body = Gson().toJson(mapOf(
            "criado_em" to Instant.now().toString(), "jogador_uuid" to uuid, "jogador" to jogador,
            "tipo" to tipo, "pokemon" to pokemon, "nivel" to nivel, "shiny" to shiny,
            "oponente" to oponente, "categoria" to categoria, "insignia" to insignia))
        if (config.getProperty("url").isNullOrBlank() || config.getProperty("chave").isNullOrBlank()) {
            try {
                Files.writeString(FabricLoader.getInstance().gameDir.resolve("cobblerank-eventos.txt"), body + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)
            } catch (ex: Exception) {
                log.error("Falha ao gravar o arquivo local", ex)
            }
            return
        }
        val request = HttpRequest.newBuilder(URI.create(config.getProperty("url").trim().trimEnd('/') + "/rest/v1/eventos"))
            .header("apikey", config.getProperty("chave").trim())
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).whenComplete { r, err ->
            if (err != null) log.error("Falha ao enviar evento: $body", err)
            else if (r.statusCode() >= 300) log.error("Banco recusou (${r.statusCode()}): ${r.body()}")
        }
    }
}
