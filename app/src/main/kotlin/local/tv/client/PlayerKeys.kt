package local.tv.client

import android.view.KeyEvent

internal enum class PlayerKey { Toggle, Play, Pause, Forward, Rewind, Settings, Controls, Stop, Consumed }

// null passes the event to Android, including both halves of a click on a menu item.
internal fun playerKey(code:Int, action:Int, repeats:Int, menu:Boolean):PlayerKey? {
    val key=when (code) {
        KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> PlayerKey.Settings
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> PlayerKey.Toggle
        KeyEvent.KEYCODE_MEDIA_PLAY -> PlayerKey.Play
        KeyEvent.KEYCODE_MEDIA_PAUSE -> PlayerKey.Pause
        KeyEvent.KEYCODE_MEDIA_STOP -> PlayerKey.Stop
        else -> if (menu) return null else when(code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_BUTTON_A -> PlayerKey.Toggle
            KeyEvent.KEYCODE_DPAD_UP -> PlayerKey.Settings
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_INFO -> PlayerKey.Controls
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_STEP_FORWARD, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> PlayerKey.Forward
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> PlayerKey.Rewind
            else -> return null
        }
    }
    if (action!=KeyEvent.ACTION_DOWN) return PlayerKey.Consumed
    if (repeats>0 && key!=PlayerKey.Forward && key!=PlayerKey.Rewind) return PlayerKey.Consumed
    return key
}
