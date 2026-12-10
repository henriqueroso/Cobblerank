package cobblerank

import com.cobblemon.mod.common.api.battles.model.actor.ActorType
import com.cobblemon.mod.common.api.events.CobblemonEvents
import com.cobblemon.mod.common.battles.actor.PlayerBattleActor
import com.google.gson.Gson
import net.fabricmc.api.ModInitializer
import net.fabricmc.loader.api.FabricLoader
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.Properties
import kotlin.io.path.*
import java.nio.file.Files
import java.nio.file.StandardOpenOption

object CobbleRank : ModInitializer {
    private val log = LoggerFactory.getLogger("cobblerank")
    private val http = HttpClient.newHttpClient()
    private val config = Properties()

    override fun onInitialize() {
        val file = FabricLoader.getInstance().configDir.resolve("cobblerank.properties")
        if (!file.exists()) file.writeText("url=\nchave=\n")
        file.reader().use { config.load(it) }
        CobblemonEvents.POKEMON_CAPTURED.subscribe { e ->
            send(e.player.uuid.toString(), e.player.gameProfile.name, "captura",
                e.pokemon.species.name, e.pokemon.level, e.pokemon.shiny)
        }

        CobblemonEvents.BATTLE_VICTORY.subscribe { e ->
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
        }
        log.info("CobbleRank ativo")
    }

    private fun send(uuid: String, jogador: String, tipo: String, pokemon: String? = null,
                     nivel: Int? = null, shiny: Boolean = false, oponente: String? = null) {
        val body = Gson().toJson(mapOf(
            "criado_em" to Instant.now().toString(), "jogador_uuid" to uuid, "jogador" to jogador,
            "tipo" to tipo, "pokemon" to pokemon, "nivel" to nivel, "shiny" to shiny, "oponente" to oponente))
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
