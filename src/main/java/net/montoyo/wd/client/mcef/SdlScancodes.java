package net.montoyo.wd.client.mcef;

/**
 * Converts SDL scancodes into Windows set-1 hardware scan codes.
 *
 * <p>Since 26.3 Minecraft reports the physical key as an SDL scancode (a USB HID usage id, the
 * same on every platform) instead of GLFW's platform-native scan code. JCEF on Windows derives
 * the key's virtual key code from a Windows scan code (see {@link ScancodeKeyEvent}), so the
 * value has to be translated before it is handed over. Doing it on the receiving client also
 * fixes a latent problem: a raw GLFW scan code was only meaningful to a client on the same OS
 * as the sender, whereas an SDL scancode means the same thing everywhere.
 *
 * <p>The extended-key prefix is deliberately not represented, to match what the old code did
 * with {@code scancode & 0xFF}: an extended key maps to its unextended twin, which is better
 * than the key doing nothing. Unknown keys return 0.
 */
final class SdlScancodes {

    /** Windows scan codes for SDL_SCANCODE_A..Z (4..29), in alphabetical order. */
    private static final int[] LETTERS = {
            0x1E, 0x30, 0x2E, 0x20, 0x12, 0x21, 0x22, 0x23, 0x17, 0x24, 0x25, 0x26, 0x32,
            0x31, 0x18, 0x19, 0x10, 0x13, 0x1F, 0x14, 0x16, 0x2F, 0x11, 0x2D, 0x15, 0x2C
    };

    private SdlScancodes() {
    }

    static int toWindowsScanCode(int sdl) {
        if (sdl >= 4 && sdl <= 29) return LETTERS[sdl - 4];
        if (sdl >= 30 && sdl <= 38) return 0x02 + (sdl - 30);   // 1..9
        if (sdl >= 58 && sdl <= 67) return 0x3B + (sdl - 58);   // F1..F10
        return switch (sdl) {
            case 39 -> 0x0B;   // 0
            case 40 -> 0x1C;   // Return
            case 41 -> 0x01;   // Escape
            case 42 -> 0x0E;   // Backspace
            case 43 -> 0x0F;   // Tab
            case 44 -> 0x39;   // Space
            case 45 -> 0x0C;   // Minus
            case 46 -> 0x0D;   // Equals
            case 47 -> 0x1A;   // Left bracket
            case 48 -> 0x1B;   // Right bracket
            case 49, 50 -> 0x2B; // Backslash, non-US hash
            case 51 -> 0x27;   // Semicolon
            case 52 -> 0x28;   // Apostrophe
            case 53 -> 0x29;   // Grave
            case 54 -> 0x33;   // Comma
            case 55 -> 0x34;   // Period
            case 56 -> 0x35;   // Slash
            case 57 -> 0x3A;   // Caps lock
            case 68 -> 0x57;   // F11
            case 69 -> 0x58;   // F12
            case 70 -> 0x37;   // Print screen
            case 71 -> 0x46;   // Scroll lock
            case 73 -> 0x52;   // Insert
            case 74 -> 0x47;   // Home
            case 75 -> 0x49;   // Page up
            case 76 -> 0x53;   // Delete
            case 77 -> 0x4F;   // End
            case 78 -> 0x51;   // Page down
            case 79 -> 0x4D;   // Right
            case 80 -> 0x4B;   // Left
            case 81 -> 0x50;   // Down
            case 82 -> 0x48;   // Up
            case 83 -> 0x45;   // Num lock
            case 84 -> 0x35;   // Keypad divide
            case 85 -> 0x37;   // Keypad multiply
            case 86 -> 0x4A;   // Keypad minus
            case 87 -> 0x4E;   // Keypad plus
            case 88 -> 0x1C;   // Keypad enter
            case 89 -> 0x4F;   // Keypad 1
            case 90 -> 0x50;   // Keypad 2
            case 91 -> 0x51;   // Keypad 3
            case 92 -> 0x4B;   // Keypad 4
            case 93 -> 0x4C;   // Keypad 5
            case 94 -> 0x4D;   // Keypad 6
            case 95 -> 0x47;   // Keypad 7
            case 96 -> 0x48;   // Keypad 8
            case 97 -> 0x49;   // Keypad 9
            case 98 -> 0x52;   // Keypad 0
            case 99 -> 0x53;   // Keypad period
            case 100 -> 0x56;  // Non-US backslash
            case 224, 228 -> 0x1D; // Left / right control
            case 225 -> 0x2A;  // Left shift
            case 226, 230 -> 0x38; // Left / right alt
            case 229 -> 0x36;  // Right shift
            default -> 0;
        };
    }
}
