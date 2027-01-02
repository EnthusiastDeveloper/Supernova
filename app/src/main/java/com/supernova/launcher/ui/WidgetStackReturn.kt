package com.supernova.launcher.ui

import com.supernova.launcher.data.SettingEnumSerializer

// When a stack swiped away from its first widget goes back to it (Return to
// the first widget): never, as the screen turns off (so an unlock finds it
// there), or once it has gone this many minutes without a touch.
@kotlinx.serialization.Serializable(with = WidgetStackReturn.Names::class)
enum class WidgetStackReturn(val minutes: Int) {
    OFF(0),
    SCREEN_OFF(0),
    AFTER_1_MIN(1),
    AFTER_5_MIN(Minutes.FIVE),
    AFTER_15_MIN(Minutes.FIFTEEN),
    AFTER_1_HOUR(Minutes.HOUR);

    // Its name in the store and in a backup, read back leniently.
    object Names : SettingEnumSerializer<WidgetStackReturn>("WidgetStackReturn", entries, OFF)
}

private object Minutes {
    const val FIVE = 5
    const val FIFTEEN = 15
    const val HOUR = 60
}
