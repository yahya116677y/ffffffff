package net.montoyo.wd.entity;

import net.montoyo.wd.client.SharedScreenStream;
import net.montoyo.wd.client.mcef.MCEFHelper;
import net.montoyo.wd.utilities.data.BlockSide;
import net.montoyo.wd.utilities.data.Rotation;
import net.montoyo.wd.utilities.math.Vector2i;

public class ScreenData {

    /**
     * Volume a newly placed screen starts at.
     *
     * <p>Deliberately not full: a screen is placed before anyone knows what the page will do,
     * and a site that opens on an autoplaying advert at 100% is painful. Turning it up is one
     * slider drag; being deafened first is not recoverable.
     */
    public static final float DEFAULT_VOLUME = 0.25f;

    /** Brightness a screen starts at: untouched, exactly as the page renders. */
    public static final float DEFAULT_BRIGHTNESS = 1.0f;

    public BlockSide side;
    public Vector2i resolution;
    public Vector2i size;
    public Object browser; // MCEFBrowser at runtime via reflection
    public int mouseType;
    public Rotation rotation;
    public boolean autoVolume;
    public String owner;
    public String url;
    public long lastClickTime;
    public String lastUrl = ""; // for detecting page navigation
    public double zoomLevel = 1.0; // browser page zoom (1.0 = 100%)
    public float volume = DEFAULT_VOLUME; // media volume, 0.0 = muted, 1.0 = full
    public float brightness = DEFAULT_BRIGHTNESS; // 0.0 = black, 1.0 = page as rendered
    public ScreenRole role = ScreenRole.UNDECIDED; // who runs this screen's page; see ScreenRole

    public ScreenData(BlockSide side, Vector2i resolution, Vector2i size, String owner) {
        this.side = side;
        this.resolution = resolution;
        this.size = size;
        this.owner = owner;
        this.url = null;
        this.rotation = Rotation.ROT_0;
        this.autoVolume = false;
        this.mouseType = 0;
        this.browser = null;
        this.lastClickTime = 0;
    }

    public boolean isLoaded() {
        return browser != null;
    }

    public void unload() {
        if (browser != null) {
            SharedScreenStream.release(browser);
            MCEFHelper.closeBrowser(browser);
            browser = null;
        }
    }
}