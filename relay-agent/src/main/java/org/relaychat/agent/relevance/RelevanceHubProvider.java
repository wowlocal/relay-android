package org.relaychat.agent.relevance;

import org.relaychat.agent.hub.HubWidget;
import org.relaychat.agent.hub.WidgetRelevance;

import java.util.List;

/**
 * The relevance engine behind the Hub's {@link WidgetRelevance} hook (nav doc §5.2; relevance design §2.6): each Hub
 * widget's compiled {@code relevance} (a 0.13.0 opaque hint reads as no spec) evaluated on surface {@code hub}. Visible
 * is the verdict's {@code show}, the score its priority (none for a widget without a spec), {@code recheckAt} its
 * {@code until}. Cheap and safe under the Hub's lock: it notifies no one.
 *
 * <p>{@link #sync} (outside the Hub's lock, whenever the list changes) also hands every widget to the engine for scenes
 * and its timer. The rest of the dynamic Hub (slots, More, scenes, stickiness, the hint's label) is
 * {@link RelevanceCompose#hub}.
 */
public final class RelevanceHubProvider implements WidgetRelevance {
    private final RelevanceEngine engine;

    public RelevanceHubProvider(RelevanceEngine engine) {
        this.engine = engine;
    }

    @Override
    public Verdict judge(HubWidget w, long nowMs) {
        if (w == null) return Verdict.VISIBLE;
        RelevanceEngine.HubAnswer a = engine.judgeHubWidget(w.bot, w.slug, w.title, w.size, w.relevance, w.data, w.updatedAt);
        return new Verdict(a.visible, a.score, a.recheckAt, a.reason);
    }

    /** The Hub list changed: every widget's record (and the engine's re-evaluation of what the Hub shows). */
    public void sync(List<HubWidget> widgets) {
        for (HubWidget w : widgets) engine.setHubWidget(w.bot, w.slug, w.relevance, w.data, w.updatedAt);
    }

    /** The target key the engine and the person use for a Hub widget ({@code hub:<bot>.<slug>}). */
    public static String target(HubWidget w) {
        return RelevanceEngine.Target.hub(w.bot, w.slug, w.title, w.size).key;
    }
}
