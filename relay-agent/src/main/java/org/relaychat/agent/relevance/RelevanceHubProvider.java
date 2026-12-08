package org.relaychat.agent.relevance;

import org.relaychat.agent.apps.Util;
import org.relaychat.agent.hub.HubWidget;
import org.relaychat.agent.hub.WidgetRelevance;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * The relevance engine behind the Hub's {@link WidgetRelevance} hook (nav doc §5.2; relevance design §2.6): each Hub
 * widget's compiled {@code relevance} (a 0.13.0 opaque hint reads as no spec) evaluated on surface {@code hub}. Visible
 * is the verdict's {@code show}, the score its priority (none for a widget without a spec), {@code recheckAt} its
 * {@code until}.
 *
 * <p>{@link #judge} runs under the Hub store's lock, on any thread (the main thread too): it never takes the engine's
 * lock. It answers from a cache; an answer that is missing or stale (the widget changed, the engine's inputs moved, its
 * {@code recheckAt} passed) is computed again on the executor ({@link #setAsync}), and {@code onChanged} tells the Hub to
 * ask again when an answer changed. Until then the old answer stands (a widget not judged yet is visible). Without an
 * executor (tests) it computes at once.
 */
public final class RelevanceHubProvider implements WidgetRelevance {
    private static final class Cached {
        final Verdict verdict;
        final String etag;
        final long generation;

        Cached(Verdict verdict, String etag, long generation) {
            this.verdict = verdict;
            this.etag = etag;
            this.generation = generation;
        }
    }

    private final RelevanceEngine engine;
    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<String, Cached>();
    private final Set<String> computing = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private volatile Executor executor;
    private volatile Runnable onChanged;

    public RelevanceHubProvider(RelevanceEngine engine) {
        this.engine = engine;
    }

    /** Where answers are computed (the Hub's lane) and how the Hub learns that one changed. */
    public void setAsync(Executor executor, Runnable onChanged) {
        this.executor = executor;
        this.onChanged = onChanged;
    }

    static String key(HubWidget w) {
        return w.bot + "." + w.slug;
    }

    static String etag(HubWidget w) {
        // checkedAt: a live card's value changes without its data_rev (relay-hub-live.md §1, §8).
        return w.updatedAt + ":" + w.dataRev + ":" + w.checkedAt + ":" + (w.relevance != null ? Util.sha256Hex(Util.toBytes(w.relevance)) : "-") + ":" + w.size;
    }

    @Override
    public Verdict judge(final HubWidget w, long nowMs) {
        if (w == null) return Verdict.VISIBLE;
        String k = key(w), tag = etag(w);
        Cached c = cache.get(k);
        boolean fresh = c != null && c.etag.equals(tag) && c.generation == engine.generation()
                && (c.verdict.recheckAt == null || nowMs < c.verdict.recheckAt);
        if (fresh) return c.verdict;
        Executor ex = executor;
        if (ex == null) return compute(w).verdict;
        if (computing.add(k)) {
            try {
                ex.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Cached before = cache.get(key(w));
                            Cached now = compute(w);
                            Runnable r = onChanged;
                            if (r != null && (before == null || !same(before.verdict, now.verdict))) r.run();
                        } finally {
                            computing.remove(key(w));
                        }
                    }
                });
            } catch (RuntimeException e) {
                computing.remove(k); // the executor is gone: the old answer stands
            }
        }
        return c != null ? c.verdict : Verdict.VISIBLE;
    }

    /** Computes and caches one widget's answer (takes the engine's lock: never call it under the Hub store's). */
    Cached compute(HubWidget w) {
        long gen = engine.generation();
        RelevanceEngine.HubAnswer a = engine.judgeHubWidget(w.bot, w.slug, w.title, w.size, w.relevance, w.data, w.dataUpdated());
        Cached c = new Cached(new Verdict(a.visible, a.score, a.recheckAt, a.reason), etag(w), gen);
        cache.put(key(w), c);
        return c;
    }

    static boolean same(Verdict a, Verdict b) {
        return a.visible == b.visible && eq(a.score, b.score) && eq(a.recheckAt, b.recheckAt) && eq(a.reason, b.reason);
    }

    private static boolean eq(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }

    /**
     * The Hub list changed (on the Hub's lane, outside its store's lock): every widget's record to the engine, and every
     * answer computed again; {@code onChanged} when one changed.
     */
    public void sync(List<HubWidget> widgets) {
        for (HubWidget w : widgets) engine.setHubWidget(w.bot, w.slug, w.relevance, w.data, w.dataUpdated());
        boolean changed = false;
        for (HubWidget w : widgets) {
            Cached before = cache.get(key(w));
            Cached now = compute(w);
            changed |= before == null || !same(before.verdict, now.verdict);
        }
        Runnable r = onChanged;
        if (changed && r != null) r.run();
    }

    /** The target key the engine and the person use for a Hub widget ({@code hub:<bot>.<slug>}). */
    public static String target(HubWidget w) {
        return RelevanceEngine.Target.hub(w.bot, w.slug, w.title, w.size).key;
    }
}
