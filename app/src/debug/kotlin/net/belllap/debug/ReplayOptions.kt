package net.belllap.debug

import net.belllap.core.statemachine.SessionConfig

/** Debug-build knobs for replays. Instrumented tests shorten the arm delay here; the default is production's. */
object ReplayOptions {
    @Volatile
    var config: SessionConfig = SessionConfig()
}
