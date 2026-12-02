package org.telegram.relay.agent;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;

import org.relaychat.agent.android.apps.Glass;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.blur3.BlurredBackgroundDrawableViewFactory;
import org.telegram.ui.Components.blur3.RenderNodeWithHash;
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable;
import org.telegram.ui.Components.blur3.drawable.color.BlurredBackgroundProviderBuilder;
import org.telegram.ui.Components.chat.ViewPositionWatcher;
import org.telegram.utils.glass.GlassEngine;
import org.telegram.utils.glass.GlassSettings;
import org.telegram.utils.glass.source.GlassSourceBitmap;
import org.telegram.utils.glass.source.GlassSourceRenderNode;

/**
 * The widgets' glass in Relay (docs/relay/AGENT-BROWSER.md §4.7, §5 B7): Telegram's {@link BlurredBackgroundDrawableViewFactory},
 * the one the tab bar uses (MainTabsActivity), over the Apps tab's static backdrop. The backdrop is recorded once into a
 * render node ({@link GlassSourceRenderNode}): the liquid glass (Android 13+, when Telegram's glass settings have it)
 * bends it, the frosted glass blurs a second node of it; each tile's drawable takes its part of the node by the tile's
 * place in the tab ({@link ViewPositionWatcher}), so nothing over web content is blurred live. Below Android 10, or with
 * no backdrop yet, the library's blur of the backdrop bitmap.
 */
final class RelayAgentGlass implements Glass.Factory {
    private final Glass.BackdropBlur fallback;
    private BlurredBackgroundDrawableViewFactory factory;
    private Object glassNode;
    private Object frostedNode;
    private Bitmap backdrop;
    private View anchor;
    private ViewGroup root;
    private ViewPositionWatcher watcher;

    RelayAgentGlass(float density) {
        fallback = new Glass.BackdropBlur(density);
    }

    /** The backdrop (shown full size in {@code anchor}, the first child of {@code root}, which does not scroll). */
    void setBackdrop(Bitmap bitmap, View anchor, ViewGroup root) {
        this.backdrop = bitmap;
        this.anchor = anchor;
        fallback.setBackdrop(bitmap, anchor);
        if (Build.VERSION.SDK_INT < 31 || bitmap == null) {
            factory = null;
            return;
        }
        if (this.root != root || watcher == null) {
            if (watcher != null) watcher.shutdown();
            watcher = new ViewPositionWatcher(root);
            this.root = root;
        }
        GlassSourceBitmap fallbackSource = new GlassSourceBitmap();
        Bitmap blurred = Glass.blurred(bitmap, 4);
        fallbackSource.setBitmap(blurred);
        // The small image scaled to the tab (the drawables place it by their offset in the root).
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.setScale(Math.max(1, root.getWidth()) / (float) blurred.getWidth(), Math.max(1, root.getHeight()) / (float) blurred.getHeight());
        fallbackSource.setMatrix(m);
        GlassSourceRenderNode glass = node(fallbackSource, 0);
        GlassSourceRenderNode frosted = node(fallbackSource, AndroidUtilities.dp(18));
        glassNode = glass;
        frostedNode = frosted;
        factory = new BlurredBackgroundDrawableViewFactory(glass, frosted, fallbackSource);
        factory.setSourceRootView(watcher, root);
        factory.setLiquidGlassEffectAllowed(true);
    }

    private GlassSourceRenderNode node(GlassSourceBitmap fallbackSource, int blur) {
        final GlassSourceRenderNode node = new GlassSourceRenderNode(fallbackSource);
        final Bitmap image = backdrop;
        final View view = anchor;
        final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        node.setupRenderer(new RenderNodeWithHash.Renderer() {
            @Override
            public void renderNodeUpdateDisplayList(Canvas canvas) {
                canvas.drawBitmap(image, null, new Rect(0, 0, Math.max(1, view.getWidth()), Math.max(1, view.getHeight())), paint);
            }
        });
        node.setSize(Math.max(1, view.getWidth()), Math.max(1, view.getHeight()));
        if (blur > 0) node.setBlur(blur);
        node.updateDisplayListIfNeeded();
        return node;
    }

    /** The anchor was laid out again (its size changed): the nodes record again. */
    void anchorResized() {
        if (backdrop != null && anchor != null && root != null) setBackdrop(backdrop, anchor, root);
    }

    @Override
    public Drawable create(View view, String style, float radiusPx, boolean dark) {
        if (Glass.NONE.equals(style)) {
            return Glass.flat(radiusPx, dark, AndroidUtilities.density);
        }
        if (Glass.LIQUID.equals(style) && factory != null) {
            BlurredBackgroundDrawable d = factory.create(view, new BlurredBackgroundProviderBuilder(null)
                    .setBackgroundColor((r, isDark) -> isDark ? 0x10FFFFFF : 0x40FFFFFF)
                    .setStrokeColorTop(0x14000000, 0x1AFFFFFF)
                    .setStrokeColorBottom(0x1F000000, 0x14FFFFFF)
                    .setShadowColor(0x14000000, 0x04FFFFFF)
                    .setShadowLayer(AndroidUtilities.dpf2(2f), 0, AndroidUtilities.dpf2(0.6f))
                    .setStrokeWidth(AndroidUtilities.dpf2(0.5f), AndroidUtilities.dpf2(0.5f))
                    .build());
            d.setRadius(radiusPx);
            return d;
        }
        return fallback.create(view, Glass.BLUR, radiusPx, dark);
    }

    @Override
    public String effective(String style) {
        if (Glass.NONE.equals(style)) return "flat";
        if (Glass.LIQUID.equals(style) && factory != null) {
            GlassSettings s = GlassEngine.getCurrentGlassSettings();
            if (!s.isBlurEnabled) return "static (Telegram's blur is off: its drawable over the blurred backdrop)";
            return s.isLiquidGlassEnabled && Build.VERSION.SDK_INT >= 33 ? "liquid" : "frosted";
        }
        return fallback.effective(Glass.BLUR);
    }

    static boolean isDark() {
        return Theme.isCurrentThemeDark();
    }
}
