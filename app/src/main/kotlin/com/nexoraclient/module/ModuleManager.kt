package com.rubidiumclient.module

import com.rubidiumclient.core.relay.RubidiumRelaySession
import com.rubidiumclient.utils.DiagLog
import com.rubidiumclient.core.commands.ChatCommands
import com.rubidiumclient.events.PacketEventBus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Module registry.
 *
 * The module rework removed every shipped module implementation. The registry
 * itself (this file), the module base class ([BaseModule]), the settings types
 * and the categories are all unchanged, so new modules can be dropped straight
 * in: extend `BaseModule`, then add one line to the `init` block below.
 *
 * The ClickGUI reads this object for everything it shows, so an empty registry
 * simply renders empty categories — nothing else had to change for it to keep
 * working.
 */
object ModuleManager {

    private val _modules = mutableListOf<BaseModule>()
    val modules: List<BaseModule> get() = _modules

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private var initialized = false

    fun registerAll(vararg mods: BaseModule) {
        if (initialized) {
            // Previously this returned in silence, so any module registered
            // after first init simply vanished with no trace anywhere. The
            // behaviour is unchanged, but it is no longer invisible: the drop
            // is written to the diag log with the module names.
            runCatching {
                DiagLog.log(
                    "ModuleManager",
                    "registerAll ignored ${mods.size} module(s) after init: " +
                        mods.joinToString { it.name }
                )
            }
            return
        }
        initialized = true
        _modules.addAll(mods)
    }

    fun register(vararg mods: BaseModule) = registerAll(*mods)

    fun getAll(): List<BaseModule> = _modules

    /**
     * Called by ConnectionManager on every new relay session.
     *
     * PacketEventBus.clear() (DashboardActivity.stopRelay / SessionManager
     * stop) nukes the ENTIRE listener set — being enabled doesn't survive it,
     * and Kotlin objects only init once, so "it registered at boot" is not a
     * guarantee. This hook is the re-registration contract: every enabled
     * module goes back on the bus, and the always-on services
     * (ChatCommands + FriendLibrary) re-arm here too (register() and
     * init() are both idempotent). WorldBlockTracker re-registers the same
     * way via GamingPacketListener.onSessionStart.
     */
    fun registerToSession(session: RubidiumRelaySession) {
        for (m in _modules) {
            if (m.isEnabled) PacketEventBus.register(m)
        }
        ChatCommands.init()
    }

    fun shortcutModules(): List<BaseModule> =
        _modules.filter { m ->
            m.settings.filterIsInstance<BoolSetting>()
                .any { it.name == "Shortcut" && it.value }
        }

    fun toggle(module: BaseModule) {
        module.setEnabled(!module.isEnabled)
        _version.value++
    }

    fun enable(module: BaseModule) {
        if (!module.isEnabled) { module.setEnabled(true); _version.value++ }
    }

    fun disable(module: BaseModule) {
        if (module.isEnabled) { module.setEnabled(false); _version.value++ }
    }

    fun disableAll() {
        _modules.filter { it.isEnabled }.forEach { it.setEnabled(false) }
        _version.value++
    }

    fun byName(name: String): BaseModule? =
        _modules.firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun byCategory(cat: ModuleCategory): List<BaseModule> =
        _modules.filter { it.category == cat }

    fun enabledCount(): Int = _modules.count { it.isEnabled }

    fun combatModules()   = byCategory(ModuleCategory.COMBAT)
    fun movementModules() = byCategory(ModuleCategory.MOVEMENT)
    fun visualModules()   = byCategory(ModuleCategory.VISUAL)
    fun playerModules()   = byCategory(ModuleCategory.PLAYER)
    fun worldModules()    = byCategory(ModuleCategory.WORLD)
    fun miscModules()     = byCategory(ModuleCategory.MISC)

    // ── Module registration ──────────────────────────────────────────────
    // No modules are registered: every implementation was removed in the
    // rework. To add one, import it and list it here, e.g.
    //
    //     registerAll(
    //         MyModule()
    //     )
    //
    init {
        registerAll()
        ChatCommands.init()
    }
}
