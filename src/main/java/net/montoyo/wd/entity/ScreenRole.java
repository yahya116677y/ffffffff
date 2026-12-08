package net.montoyo.wd.entity;

/**
 * What this client does for one screen now that its page is shared between players.
 *
 * <p>One page runs per screen, on one player's machine, and everyone else is shown its picture.
 * That is the only way for everyone to see exactly the same thing: with a browser per player,
 * anything the page does on its own (a video, an advert, a clock, a login) differs from player
 * to player, however carefully their clicks are copied between them.
 */
public enum ScreenRole {
    /** Not told yet who runs the page. Shows nothing and ignores input. */
    UNDECIDED,
    /** Runs the real browser, takes everyone's input, and sends its picture to the rest. */
    HOST,
    /** Has no page of its own; shows the picture the host sends. */
    VIEWER
}
