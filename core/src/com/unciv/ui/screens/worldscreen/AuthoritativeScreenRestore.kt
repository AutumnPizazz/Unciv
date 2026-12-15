package com.unciv.ui.screens.worldscreen

import com.unciv.ui.screens.basescreen.BaseScreen

/** A screen that can recreate itself on top of the newly loaded world screen after an authoritative checkpoint. */
interface AuthoritativeRestorableScreen {
    /** Called on the GL thread. Return `null` while a popup prevents refresh, otherwise a factory. */
    fun createAuthoritativeRestore(): ((WorldScreen) -> BaseScreen?)?
}
