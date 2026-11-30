package org.lineageos.pcremote.server

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.input.InputManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import java.util.concurrent.atomic.AtomicInteger

/**
 * Turns client input into Android input events on one display (INJECT_EVENTS, platform
 * signature).
 *
 * Keys arrive as PC scancodes, which name a key's place. Each maps to the key code at that place
 * on a US keyboard, then to what the attached keyboard's layout puts there
 * ([InputDevice.getKeyCodeForKeyLocation]); events carry that keyboard's device id, so apps read
 * characters with the layout the user chose for it. Unicode input from clients is typed with the
 * virtual keyboard's character map.
 */
class InputInjector(private val context: Context, private val displayId: Int = Display.DEFAULT_DISPLAY) {
    private val input = context.getSystemService(InputManager::class.java)
    private val logged = AtomicInteger()
    private var meta = 0
    private var locks = 0
    private var buttons = 0
    private var downTime = 0L
    private var swallowNumLock = false

    /** The first real keyboard, whose layout characters should follow; the virtual one otherwise. */
    private val keyboard: InputDevice? =
        InputDevice.getDeviceIds().asSequence().mapNotNull(InputDevice::getDevice)
            .firstOrNull { !it.isVirtual && it.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC }

    private val keyboardId = keyboard?.id ?: KeyCharacterMap.VIRTUAL_KEYBOARD

    // ---- keyboard ----

    fun onKeyboard(flags: Int, code: Int) {
        val down = flags and KBD_RELEASE == 0
        if (flags and KBD_EXTENDED1 != 0 && code == PAUSE_CTRL) {
            swallowNumLock = true
            key(KeyEvent.KEYCODE_BREAK, down)
            return
        }
        if (swallowNumLock && code == NUM_LOCK_SCANCODE) {
            if (!down) swallowNumLock = false
            return
        }
        val scancode = code or (if (flags and KBD_EXTENDED != 0) EXTENDED else 0)
        val location = SCANCODE_KEYS[scancode] ?: return
        val keyCode = keyboard?.getKeyCodeForKeyLocation(location)?.takeIf { it != KeyEvent.KEYCODE_UNKNOWN } ?: location
        trackModifier(keyCode, down)
        key(keyCode, down)
    }

    fun onUnicode(flags: Int, code: Int) {
        if (flags and KBD_RELEASE != 0) return
        val text = String(Character.toChars(code))
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
        if (events != null) {
            events.forEach { inject(KeyEvent.changeTimeRepeat(it, SystemClock.uptimeMillis(), 0)) }
            return
        }
        @Suppress("DEPRECATION")
        inject(KeyEvent(SystemClock.uptimeMillis(), text, KeyCharacterMap.VIRTUAL_KEYBOARD, 0))
    }

    /** Caps, Num and Scroll Lock as the client has them. */
    fun onSynchronize(flags: Int) {
        locks = LOCK_FLAGS.entries.fold(0) { state, (flag, metaBit) -> if (flags and flag != 0) state or metaBit else state }
    }

    private fun trackModifier(keyCode: Int, down: Boolean) {
        val bits = MODIFIER_META[keyCode] ?: return
        meta = if (down) meta or bits else meta and bits.inv()
    }

    private fun key(keyCode: Int, down: Boolean) {
        val now = SystemClock.uptimeMillis()
        val action = if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
        val event = KeyEvent(now, now, action, keyCode, 0, meta or locks, keyboardId, 0, 0, InputDevice.SOURCE_KEYBOARD)
        event.setDisplayId(displayId)
        inject(event)
    }

    // ---- mouse ----

    fun onMouse(flags: Int, x: Int, y: Int) {
        when {
            flags and PTR_WHEEL != 0 -> scroll(MotionEvent.AXIS_VSCROLL, flags, x, y)
            flags and PTR_HWHEEL != 0 -> scroll(MotionEvent.AXIS_HSCROLL, flags, x, y)
            else -> {
                BUTTONS.entries.firstOrNull { (flag, _) -> flags and flag != 0 }?.let { (_, button) ->
                    button(button, flags and PTR_DOWN != 0, x, y)
                    return
                }
                if (flags and PTR_MOVE != 0) move(x, y)
            }
        }
    }

    fun onExtendedMouse(flags: Int, x: Int, y: Int) {
        val button = EXTENDED_BUTTONS.entries.firstOrNull { (flag, _) -> flags and flag != 0 }?.value ?: return
        button(button, flags and PTR_XDOWN != 0, x, y)
    }

    private fun move(x: Int, y: Int) {
        val action = if (buttons == 0) MotionEvent.ACTION_HOVER_MOVE else MotionEvent.ACTION_MOVE
        motion(action, x, y)
    }

    private fun button(button: Int, down: Boolean, x: Int, y: Int) {
        if (down) {
            val first = buttons == 0
            buttons = buttons or button
            if (first) {
                downTime = SystemClock.uptimeMillis()
                motion(MotionEvent.ACTION_DOWN, x, y)
            }
            motion(MotionEvent.ACTION_BUTTON_PRESS, x, y, actionButton = button)
            return
        }
        if (buttons and button == 0) return
        buttons = buttons and button.inv()
        motion(MotionEvent.ACTION_BUTTON_RELEASE, x, y, actionButton = button)
        if (buttons == 0) motion(MotionEvent.ACTION_UP, x, y)
    }

    /** RDP wheel units: the low 8 bits, negative when the flag says so; 120 is one notch. */
    private fun scroll(axis: Int, flags: Int, x: Int, y: Int) {
        val amount = flags and WHEEL_ROTATION_MASK
        val units = if (flags and PTR_WHEEL_NEGATIVE != 0) amount - 0x100 else amount
        motion(MotionEvent.ACTION_SCROLL, x, y, axis = axis, axisValue = units / WHEEL_NOTCH)
    }

    private fun motion(action: Int, x: Int, y: Int, actionButton: Int = 0, axis: Int = -1, axisValue: Float = 0f) {
        val now = SystemClock.uptimeMillis()
        val properties = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x.toFloat()
            this.y = y.toFloat()
            pressure = if (buttons != 0) 1f else 0f
            size = 1f
            if (axis >= 0) setAxisValue(axis, axisValue)
        }
        val event = MotionEvent.obtain(
            if (buttons != 0) downTime else now, now, action, 1, arrayOf(properties), arrayOf(coords),
            meta or locks, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0,
        )
        if (actionButton != 0) event.setActionButton(actionButton)
        event.setDisplayId(displayId)
        inject(event)
        event.recycle()
    }

    /** A new session: its first injections are logged again, with the permission state. */
    fun startLogging() {
        logged.set(0)
        val granted = context.checkSelfPermission(Manifest.permission.INJECT_EVENTS) == PackageManager.PERMISSION_GRANTED
        Log.i(TAG, "input: INJECT_EVENTS ${if (granted) "granted" else "missing"}, display $displayId, keyboard $keyboardId")
    }

    private fun inject(event: android.view.InputEvent) {
        val injected = runCatching { input.injectInputEvent(event, InputManager.INJECT_INPUT_EVENT_MODE_ASYNC) }
            .onFailure { Log.w(TAG, "input not injected: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrDefault(false)
        // Pointer moves would use up the logged events before the first click.
        if (injected && event is MotionEvent && event.actionMasked == MotionEvent.ACTION_HOVER_MOVE) return
        val count = logged.incrementAndGet()
        // Never the event itself: its key codes and positions would put a typed password in the log.
        val kind = event.javaClass.simpleName
        if (count <= LOG_LIMIT) Log.i(TAG, "injected=$injected $kind")
        if (!injected && count in (LOG_LIMIT + 1)..FAILURE_LOG_LIMIT) Log.w(TAG, "injected=false $kind")
    }

    private companion object {
        const val TAG = "PcRemote"
        /** Injections logged per session at INFO; failures after them, up to the second limit. */
        const val LOG_LIMIT = 10
        const val FAILURE_LOG_LIMIT = 50

        const val EXTENDED = 0x100
        const val KBD_EXTENDED = 0x0100
        const val KBD_EXTENDED1 = 0x0200
        const val KBD_RELEASE = 0x8000
        const val PAUSE_CTRL = 0x1D
        const val NUM_LOCK_SCANCODE = 0x45

        const val PTR_HWHEEL = 0x0400
        const val PTR_WHEEL = 0x0200
        const val PTR_WHEEL_NEGATIVE = 0x0100
        const val WHEEL_ROTATION_MASK = 0x00FF
        const val PTR_MOVE = 0x0800
        const val PTR_DOWN = 0x8000
        const val PTR_XDOWN = 0x8000
        const val WHEEL_NOTCH = 120f

        val BUTTONS = mapOf(
            0x1000 to MotionEvent.BUTTON_PRIMARY,
            0x2000 to MotionEvent.BUTTON_SECONDARY,
            0x4000 to MotionEvent.BUTTON_TERTIARY,
        )
        val EXTENDED_BUTTONS = mapOf(
            0x0001 to MotionEvent.BUTTON_BACK,
            0x0002 to MotionEvent.BUTTON_FORWARD,
        )

        val LOCK_FLAGS = mapOf(
            0x01 to KeyEvent.META_SCROLL_LOCK_ON,
            0x02 to KeyEvent.META_NUM_LOCK_ON,
            0x04 to KeyEvent.META_CAPS_LOCK_ON,
        )

        val MODIFIER_META = mapOf(
            KeyEvent.KEYCODE_SHIFT_LEFT to (KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON),
            KeyEvent.KEYCODE_SHIFT_RIGHT to (KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_RIGHT_ON),
            KeyEvent.KEYCODE_CTRL_LEFT to (KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON),
            KeyEvent.KEYCODE_CTRL_RIGHT to (KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_RIGHT_ON),
            KeyEvent.KEYCODE_ALT_LEFT to (KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON),
            KeyEvent.KEYCODE_ALT_RIGHT to (KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON),
            KeyEvent.KEYCODE_META_LEFT to (KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON),
            KeyEvent.KEYCODE_META_RIGHT to (KeyEvent.META_META_ON or KeyEvent.META_META_RIGHT_ON),
        )

        /** PC scancodes (set 1, 0x100 for the E0 prefix) to the key at that place on a US keyboard. */
        val SCANCODE_KEYS: Map<Int, Int> = buildMap {
            put(0x01, KeyEvent.KEYCODE_ESCAPE)
            for (n in 1..9) put(0x01 + n, KeyEvent.KEYCODE_0 + n)
            put(0x0B, KeyEvent.KEYCODE_0)
            "QWERTYUIOP".forEachIndexed { i, c -> put(0x10 + i, KeyEvent.KEYCODE_A + (c - 'A')) }
            "ASDFGHJKL".forEachIndexed { i, c -> put(0x1E + i, KeyEvent.KEYCODE_A + (c - 'A')) }
            "ZXCVBNM".forEachIndexed { i, c -> put(0x2C + i, KeyEvent.KEYCODE_A + (c - 'A')) }
            for (n in 1..10) put(0x3A + n, KeyEvent.KEYCODE_F1 + n - 1)
            putAll(
                mapOf(
                    0x0C to KeyEvent.KEYCODE_MINUS, 0x0D to KeyEvent.KEYCODE_EQUALS, 0x0E to KeyEvent.KEYCODE_DEL,
                    0x0F to KeyEvent.KEYCODE_TAB, 0x1A to KeyEvent.KEYCODE_LEFT_BRACKET, 0x1B to KeyEvent.KEYCODE_RIGHT_BRACKET,
                    0x1C to KeyEvent.KEYCODE_ENTER, 0x1D to KeyEvent.KEYCODE_CTRL_LEFT, 0x27 to KeyEvent.KEYCODE_SEMICOLON,
                    0x28 to KeyEvent.KEYCODE_APOSTROPHE, 0x29 to KeyEvent.KEYCODE_GRAVE, 0x2A to KeyEvent.KEYCODE_SHIFT_LEFT,
                    0x2B to KeyEvent.KEYCODE_BACKSLASH, 0x33 to KeyEvent.KEYCODE_COMMA, 0x34 to KeyEvent.KEYCODE_PERIOD,
                    0x35 to KeyEvent.KEYCODE_SLASH, 0x36 to KeyEvent.KEYCODE_SHIFT_RIGHT, 0x37 to KeyEvent.KEYCODE_NUMPAD_MULTIPLY,
                    0x38 to KeyEvent.KEYCODE_ALT_LEFT, 0x39 to KeyEvent.KEYCODE_SPACE, 0x3A to KeyEvent.KEYCODE_CAPS_LOCK,
                    0x45 to KeyEvent.KEYCODE_NUM_LOCK, 0x46 to KeyEvent.KEYCODE_SCROLL_LOCK,
                    0x47 to KeyEvent.KEYCODE_NUMPAD_7, 0x48 to KeyEvent.KEYCODE_NUMPAD_8, 0x49 to KeyEvent.KEYCODE_NUMPAD_9,
                    0x4A to KeyEvent.KEYCODE_NUMPAD_SUBTRACT, 0x4B to KeyEvent.KEYCODE_NUMPAD_4, 0x4C to KeyEvent.KEYCODE_NUMPAD_5,
                    0x4D to KeyEvent.KEYCODE_NUMPAD_6, 0x4E to KeyEvent.KEYCODE_NUMPAD_ADD, 0x4F to KeyEvent.KEYCODE_NUMPAD_1,
                    0x50 to KeyEvent.KEYCODE_NUMPAD_2, 0x51 to KeyEvent.KEYCODE_NUMPAD_3, 0x52 to KeyEvent.KEYCODE_NUMPAD_0,
                    0x53 to KeyEvent.KEYCODE_NUMPAD_DOT, 0x56 to KeyEvent.KEYCODE_BACKSLASH, 0x57 to KeyEvent.KEYCODE_F11,
                    0x58 to KeyEvent.KEYCODE_F12, 0x59 to KeyEvent.KEYCODE_NUMPAD_EQUALS, 0x70 to KeyEvent.KEYCODE_KATAKANA_HIRAGANA,
                    0x73 to KeyEvent.KEYCODE_RO, 0x79 to KeyEvent.KEYCODE_HENKAN, 0x7B to KeyEvent.KEYCODE_MUHENKAN,
                    0x7D to KeyEvent.KEYCODE_YEN, 0x7E to KeyEvent.KEYCODE_NUMPAD_COMMA,
                    EXTENDED or 0x1C to KeyEvent.KEYCODE_NUMPAD_ENTER, EXTENDED or 0x1D to KeyEvent.KEYCODE_CTRL_RIGHT,
                    EXTENDED or 0x35 to KeyEvent.KEYCODE_NUMPAD_DIVIDE, EXTENDED or 0x37 to KeyEvent.KEYCODE_SYSRQ,
                    EXTENDED or 0x38 to KeyEvent.KEYCODE_ALT_RIGHT, EXTENDED or 0x47 to KeyEvent.KEYCODE_MOVE_HOME,
                    EXTENDED or 0x48 to KeyEvent.KEYCODE_DPAD_UP, EXTENDED or 0x49 to KeyEvent.KEYCODE_PAGE_UP,
                    EXTENDED or 0x4B to KeyEvent.KEYCODE_DPAD_LEFT, EXTENDED or 0x4D to KeyEvent.KEYCODE_DPAD_RIGHT,
                    EXTENDED or 0x4F to KeyEvent.KEYCODE_MOVE_END, EXTENDED or 0x50 to KeyEvent.KEYCODE_DPAD_DOWN,
                    EXTENDED or 0x51 to KeyEvent.KEYCODE_PAGE_DOWN, EXTENDED or 0x52 to KeyEvent.KEYCODE_INSERT,
                    EXTENDED or 0x53 to KeyEvent.KEYCODE_FORWARD_DEL, EXTENDED or 0x5B to KeyEvent.KEYCODE_META_LEFT,
                    EXTENDED or 0x5C to KeyEvent.KEYCODE_META_RIGHT, EXTENDED or 0x5D to KeyEvent.KEYCODE_MENU,
                    EXTENDED or 0x20 to KeyEvent.KEYCODE_VOLUME_MUTE, EXTENDED or 0x2E to KeyEvent.KEYCODE_VOLUME_DOWN,
                    EXTENDED or 0x30 to KeyEvent.KEYCODE_VOLUME_UP, EXTENDED or 0x22 to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                    EXTENDED or 0x19 to KeyEvent.KEYCODE_MEDIA_NEXT, EXTENDED or 0x10 to KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                    EXTENDED or 0x24 to KeyEvent.KEYCODE_MEDIA_STOP,
                ),
            )
        }
    }
}
