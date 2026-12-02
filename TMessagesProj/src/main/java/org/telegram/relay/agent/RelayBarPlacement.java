package org.telegram.relay.agent;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ArticleViewer;

import java.lang.ref.WeakReference;

/**
 * Keeps a bar on a browser's window view 64 dp above the navigation bar, and 8 dp above the keyboard while one is up,
 * with the page's WebView ending above the bar then (so the focused field scrolls into view above it, not under it):
 * the rules of {@code RelayAgentUi}'s agent bar (docs/relay/AGENT-BROWSER.md §4.8), for the person page of
 * {@code relay.browse} ({@link RelayPersonPage}), whose bar must not cover the sign-in form it asks the person to fill.
 * Main thread.
 */
final class RelayBarPlacement implements ViewTreeObserver.OnPreDrawListener {
    private final View bar;
    private final ViewGroup parent;
    private final WeakReference<ArticleViewer> viewer;
    private int margin = -1;
    private WeakReference<android.webkit.WebView> inset = new WeakReference<android.webkit.WebView>(null);
    private int insetPx;

    RelayBarPlacement(View bar, ViewGroup parent, ArticleViewer viewer) {
        this.bar = bar;
        this.parent = parent;
        this.viewer = new WeakReference<ArticleViewer>(viewer);
        bar.getViewTreeObserver().addOnPreDrawListener(this);
    }

    void detach() {
        bar.getViewTreeObserver().removeOnPreDrawListener(this);
        android.webkit.WebView w = inset.get();
        if (w != null) setInset(w, 0);
        inset = new WeakReference<android.webkit.WebView>(null);
    }

    @Override
    public boolean onPreDraw() {
        if (bar.getParent() != parent) return true;
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(parent);
        int ime = insets != null && insets.isVisible(WindowInsetsCompat.Type.ime()) ? insets.getInsets(WindowInsetsCompat.Type.ime()).bottom : 0;
        int nav = insets != null ? insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom : AndroidUtilities.navigationBarHeight;
        int resting = AndroidUtilities.dp(64) + nav;
        int[] loc = new int[2];
        parent.getLocationInWindow(loc);
        int parentBottom = loc[1] + parent.getHeight();
        int windowHeight = parent.getRootView().getHeight();
        int bottom = parentBottom - resting;
        if (ime > 0) bottom = Math.min(windowHeight - resting, windowHeight - ime - AndroidUtilities.dp(8));
        int m = Math.max(0, parentBottom - bottom);
        if (m != margin) {
            margin = m;
            ViewGroup.LayoutParams lp = bar.getLayoutParams();
            if (lp instanceof FrameLayout.LayoutParams) {
                ((FrameLayout.LayoutParams) lp).bottomMargin = m;
                bar.setLayoutParams(lp);
                return false;
            }
        }
        int barTop = parentBottom - m - bar.getHeight();
        return !insetWebView(ime > 0 && bar.isShown() && bar.getHeight() > 0 ? barTop - AndroidUtilities.dp(8) : -1);
    }

    private boolean insetWebView(int limit) {
        ArticleViewer v = viewer.get();
        android.webkit.WebView w = RelayBrowserHost.webView(v);
        if (w == null || !(w.getParent() instanceof ViewGroup)) return false;
        int px = 0;
        if (limit >= 0) {
            ViewGroup container = (ViewGroup) w.getParent();
            int[] loc = new int[2];
            container.getLocationInWindow(loc);
            px = Math.max(0, loc[1] + container.getHeight() - container.getPaddingBottom() - limit);
            px = Math.min(px, container.getHeight() / 2);
        }
        if (px == insetPx && inset.get() == w) return false;
        boolean grew = px > insetPx;
        insetPx = px;
        inset = new WeakReference<android.webkit.WebView>(w);
        if (!setInset(w, px)) return false;
        if (grew) {
            final android.webkit.WebView view = w;
            AndroidUtilities.runOnUIThread(new Runnable() {
                @Override
                public void run() {
                    view.evaluateJavascript("(function(){var e=document.activeElement;if(e&&e!==document.body&&e.scrollIntoView)"
                            + "e.scrollIntoView({block:'nearest',inline:'nearest'});})()", null);
                }
            }, 120);
        }
        return true;
    }

    private static boolean setInset(android.webkit.WebView w, int px) {
        ViewGroup.LayoutParams lp = w.getLayoutParams();
        if (!(lp instanceof ViewGroup.MarginLayoutParams) || ((ViewGroup.MarginLayoutParams) lp).bottomMargin == px) return false;
        ((ViewGroup.MarginLayoutParams) lp).bottomMargin = px;
        w.setLayoutParams(lp);
        return true;
    }
}
