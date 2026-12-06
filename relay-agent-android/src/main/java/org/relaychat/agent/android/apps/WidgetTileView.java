package org.relaychat.agent.android.apps;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Outline;
import android.graphics.drawable.Drawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import org.relaychat.agent.apps.WidgetKey;

/**
 * One widget's surface (iOS {@code RelayWidgetTileView}): the glass, then the transparent web view, then its snapshot
 * over it until the live page is ready (and while scrolling under {@code snapshotWhileScrolling}), clipped to the glass's
 * rounded rect. The tile never owns the web view: the widget host moves it in ({@link #adopt}) and out without
 * reloading.
 */
public final class WidgetTileView extends FrameLayout {
    public WidgetKey key;
    private final View glass;
    private final FrameLayout clip;
    final FrameLayout webContainer;
    private final ImageView snapshotView;
    private final TextView placeholder;
    private boolean liveShown;
    private float cornerRadius;
    private String glassStyle = "";

    public WidgetTileView(Context context) {
        super(context);
        glass = new View(context);
        glass.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(glass, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        clip = new FrameLayout(context);
        clip.setClipToOutline(true);
        clip.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), cornerRadius);
            }
        });
        addView(clip, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webContainer = new FrameLayout(context);
        clip.addView(webContainer, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        snapshotView = new ImageView(context);
        // Fit to width from the top (pass 8): a picture of another size is never stretched (it is stale and re-rendered).
        snapshotView.setScaleType(ImageView.ScaleType.MATRIX);
        snapshotView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fitSnapshot());
        snapshotView.setAlpha(0f);
        snapshotView.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        clip.addView(snapshotView, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        placeholder = new TextView(context);
        placeholder.setGravity(Gravity.CENTER);
        placeholder.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 30);
        placeholder.setAlpha(0.35f);
        placeholder.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        clip.addView(placeholder, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    public void setCornerRadius(float px) {
        if (cornerRadius != px) {
            cornerRadius = px;
            clip.invalidateOutline();
        }
    }

    public float cornerRadius() {
        return cornerRadius;
    }

    /** The glass behind the widget ({@code liquid}, {@code blur} or {@code none}): a drawable of the tab's glass factory. */
    public void setGlass(String style, Drawable drawable) {
        glassStyle = style;
        glass.setBackground(drawable);
    }

    public String glassStyle() {
        return glassStyle;
    }

    public View glassView() {
        return glass;
    }

    public void setPlaceholder(String text) {
        placeholder.setText(text);
    }

    public boolean liveShown() {
        return liveShown;
    }

    public FrameLayout webContainer() {
        return webContainer;
    }

    /** The live web view comes into the tile (from the holder or another tile) without reloading. */
    public void adopt(WebView webView) {
        if (webView.getParent() == webContainer) return;
        if (webView.getParent() instanceof ViewGroup) ((ViewGroup) webView.getParent()).removeView(webView);
        webContainer.removeAllViews();
        webContainer.addView(webView, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** The web view in the tile, or null. */
    public WebView webView() {
        return webContainer.getChildCount() > 0 && webContainer.getChildAt(0) instanceof WebView ? (WebView) webContainer.getChildAt(0) : null;
    }

    /** Shows the snapshot over the web view (or the placeholder when there is none). */
    public void showSnapshot(Bitmap image) {
        liveShown = false;
        snapshotView.animate().cancel();
        placeholder.animate().cancel();
        if (image != null) {
            snapshotView.setImageBitmap(image);
            fitSnapshot();
            snapshotView.setAlpha(1f);
            placeholder.setAlpha(0f);
        } else {
            snapshotView.setImageDrawable(null);
            snapshotView.setAlpha(0f);
            placeholder.setAlpha(0.35f);
        }
    }

    private final android.graphics.Matrix snapshotMatrix = new android.graphics.Matrix();

    private void fitSnapshot() {
        android.graphics.drawable.Drawable d = snapshotView.getDrawable();
        int w = snapshotView.getWidth();
        if (d == null || d.getIntrinsicWidth() <= 0 || w <= 0) return;
        float k = w / (float) d.getIntrinsicWidth();
        snapshotMatrix.setScale(k, k);
        snapshotView.setImageMatrix(snapshotMatrix);
    }

    /** A newer snapshot; what shows does not change. */
    public void updateSnapshot(Bitmap image) {
        if (image == null) return;
        snapshotView.setImageBitmap(image);
        fitSnapshot();
        if (!liveShown) {
            snapshotView.setAlpha(1f);
            placeholder.setAlpha(0f);
        }
    }

    /** The live page is ready: the snapshot fades out over it (200 ms) or goes at once. */
    public void revealLive(boolean animated) {
        liveShown = true;
        webContainer.setVisibility(VISIBLE);
        if (animated && snapshotView.getAlpha() > 0f) {
            snapshotView.animate().alpha(0f).setDuration(200).start();
            placeholder.animate().alpha(0f).setDuration(200).start();
        } else {
            snapshotView.animate().cancel();
            snapshotView.setAlpha(0f);
            placeholder.setAlpha(0f);
        }
    }

    public void setLiveHidden(boolean hidden) {
        webContainer.setVisibility(hidden ? INVISIBLE : VISIBLE);
        if (hidden) liveShown = false;
    }

    /** What the tile shows now: {@code live}, {@code snapshot} or {@code placeholder}. */
    public String showing() {
        if (liveShown && webContainer.getChildCount() > 0) return "live";
        return snapshotView.getAlpha() > 0f ? "snapshot" : "placeholder";
    }

    /** The tile is reused for something else. */
    public void clear() {
        key = null;
        liveShown = false;
        webContainer.setVisibility(VISIBLE);
        webContainer.removeAllViews();
        snapshotView.setImageDrawable(null);
        snapshotView.setAlpha(0f);
        placeholder.setAlpha(0.35f);
    }

    /** The morph flies this tile's picture: the glass and the widget hide meanwhile (the name below stays). */
    public void setMorphHidden(boolean hidden) {
        setVisibility(hidden ? INVISIBLE : VISIBLE);
    }
}
