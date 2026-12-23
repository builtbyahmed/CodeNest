package com.codenest.ide

/**
 * Tiny shared state between the foreground [ServerService] and [MainActivity].
 * Single process, so a plain object with volatile fields is enough.
 */
object ServerState {

    enum class Phase { IDLE, INSTALLING, STARTING, READY, ERROR }

    const val PORT = 18088
    const val URL = "http://127.0.0.1:$PORT/"

    @Volatile var phase: Phase = Phase.IDLE
    @Volatile var message: String = ""
    // 0..100 during first-run extraction; -1 when not applicable.
    @Volatile var installProgress: Int = -1

    // True while the AI agents download in the background (the editor is usable).
    @Volatile var agentsInstalling: Boolean = false

    // Newer versions of the agents' extensions are on the disk; a reload of the editor starts them.
    @Volatile var agentsUpdated: Boolean = false

    // The app is on the screen now.
    @Volatile var visible: Boolean = false
}
