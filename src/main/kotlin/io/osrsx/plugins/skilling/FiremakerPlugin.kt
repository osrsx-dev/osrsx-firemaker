package io.osrsx.plugins.skilling

import io.osrsx.api.BreakManager
import io.osrsx.api.Skill
import io.osrsx.api.Tile
import io.osrsx.api.get
import io.osrsx.config.PluginConfig
import io.osrsx.plugin.HasOverlay
import io.osrsx.plugin.PluginDescriptor
import io.osrsx.plugin.ScriptGui
import io.osrsx.script.Script
import io.osrsx.script.ScriptDslPlugin
import io.osrsx.script.ScriptScope
import io.osrsx.script.openBank
import io.osrsx.script.script
import io.osrsx.script.withdrawItem
import io.osrsx.util.Rng
import kotlin.time.Duration.Companion.seconds

/**
 * Sample firemaking plugin: light a configured log with a tinderbox, stepping one tile west after each
 * fire so the next light isn't blocked by the fire underfoot. When out of logs it optionally banks and
 * withdraws a fresh inventory, else stops.
 *
 * Authored with the **Script DSL** ([ScriptDslPlugin]): the bot is one linear [script] body whose
 * cooperative waits ([ScriptScope.sleep] / [waitWhile]) yield the loop thread between actions. The body
 * carries its own login/yield/stop/input-lock/run/dialogue/antiban scaffolding (the coroutine counterpart
 * of the old `SkillingLoop`) and drives banking through the handler builders ([openBank] / [withdrawItem]).
 *
 * Still shows an alt-drag stats overlay ([SkillOverlay]) and honours stop-at-level / stop-after-minutes
 * targets via skilling-lib's [SkillStats] / [StopTargets]; the DSL data box mirrors the live status word.
 */
@PluginDescriptor(
    name = "Firemaker",
    description = "Lights a configured log with a tinderbox.",
    author = "osrsx",
    tags = ["skilling", "firemaking", "processing"],
)
class FiremakerPlugin : ScriptDslPlugin(), HasOverlay {

    object Config : PluginConfig("firemaker") {
        // Confine the log picker to real logs (the shared tier table) instead of the whole item catalogue.
        var logs by itemItem("logs", "Log name", "Logs", "Item name of the logs to burn",
            choices = SkillTiers.TREES.map { it.log }, browse = true)
        var restock by boolItem("restock", "Bank & restock", true, "Bank and withdraw more logs when out")

        var lockInput by boolItem("lockInput", "Lock user input", false,
            "While running, ignore physical mouse/keyboard input so it can't disrupt the bot", section = "Antiban")
        var stopAtLevel by intItem("stopAtLevel", "Stop at level", 0, 0, 99, "Stop when Firemaking hits this level (0 = never)", "Stopping")
        var stopAfterMins by intItem("stopAfterMins", "Stop after (min)", 0, 0, 100_000, "Stop after this many minutes (0 = never)", "Stopping")
    }

    override fun config() = Config

    private val stats by lazy { SkillStats(ctx, Skill.FIREMAKING) }
    private val stops by lazy {
        StopTargets(stats, level = { Config.stopAtLevel }, count = { 0 }, gp = { 0 }, minutes = { Config.stopAfterMins })
    }
    private val breaks: BreakManager? get() = services.get<BreakManager>()

    override fun onScriptStart() { stats.start() }

    override fun onScriptStop() { releaseInput() }

    override fun script(): Script = script("Firemaking") {
        while (!isStopping) {
            if (!login.isLoggedIn()) { login.login(); sleep(1500L); continue }
            if (coordination.shouldYield()) { sleep(1200L..2000L); continue } // yield to a higher-priority plugin
            stops.reason()?.let { log.i("stopping — $it"); releaseInput(); return@script }
            applyInputLock()
            if (breaks?.onBreak() == true) { sleep(2000L..5000L); continue } // account-wide break: idle
            walking.manageRun()
            if (dialogues.inDialogue()) { dialogues.continueAuto(); sleep(600L..1000L); continue }
            if (Rng.chance(ANTIBAN_IDLE_CHANCE)) { sleep(1500L..4000L); continue } // antiban micro-idle

            if (me?.animation != IDLE) { report("lighting"); sleep(600L..1100L); continue } // a light is in progress
            if (Config.logs !in inventory) { if (!restock()) return@script; continue }
            if (TINDERBOX !in inventory) { report("no tinderbox"); log.i("no tinderbox — stopping"); return@script }

            lightLog()
        }
    }

    /** Light one log: sidestep west off any fire on the current tile, else combine tinderbox + log and burn it down. */
    private suspend fun ScriptScope.lightLog() {
        report("lighting")
        val tile = myTile
        if (tile != null && fireOnTile(tile)) {
            walking.walkStep(Tile(tile.x - 1, tile.y, tile.plane))
            sleep(500L..900L)
            return
        }
        inventory.combine(TINDERBOX, Config.logs)
        sleep(900L..1500L)
        waitWhile(30.seconds) { me?.animation != IDLE } // idle out the light animation before the next log
    }

    /** True when a fire already burns on [tile] — light there would be blocked, so [lightLog] sidesteps first. */
    private fun ScriptScope.fireOnTile(tile: Tile): Boolean =
        objects.query().named("Fire").withinArea(tile, tile).any()

    /** Bank and refill on logs (plus a tinderbox if missing). Returns false to stop when out of logs and restock is off. */
    private suspend fun ScriptScope.restock(): Boolean {
        if (!Config.restock) { report("out of logs"); log.i("out of logs — stopping"); return false }
        report("banking")
        if (!openBank()) return true
        if (TINDERBOX !in inventory) withdrawItem(TINDERBOX, 1)
        withdrawItem(Config.logs, 0) // 0 = All
        bank.close()
        sleep(600L..1000L)
        return true
    }

    /** Mirror [status] into both the DSL data box and the [SkillOverlay] stats line. */
    private fun ScriptScope.report(word: String) {
        status(word)
        stats.status = word
    }

    private fun applyInputLock() {
        val want = Config.lockInput
        if (want && !input.isLocked()) input.lock()
        else if (!want && input.isLocked()) input.unlock()
    }

    private fun releaseInput() { if (input.isLocked()) input.unlock() }

    override fun overlayTitle() = "Firemaking"

    override fun onOverlay(gui: ScriptGui) = SkillOverlay.render(gui, stats)

    private companion object {
        const val TINDERBOX = "Tinderbox"
        const val IDLE = -1
        const val ANTIBAN_IDLE_CHANCE = 0.03
    }
}
