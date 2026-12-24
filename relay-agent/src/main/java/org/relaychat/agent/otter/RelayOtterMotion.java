package org.relaychat.agent.otter;

/**
 * One jump, in seconds, fractions of window height and radians. Same timeline
 * as RelayBrowserKit's RelayOtterMotion. A View reuses one instance per draw.
 */
public final class RelayOtterMotion {
    public static final float DURATION = 0.96f;
    public static final float SIZE = 0.837f;
    public static final float GROUND = 0.96f;

    public float lift, drift, tilt, tail, feet, width, height, shadowSize, shadowOpacity, badgeScale, badgeOpacity;

    private static float ease(float t, float start, float end) {
        float u = Math.max(0, Math.min(1, (t - start) / (end - start)));
        return u * u * (3 - 2 * u);
    }

    private static float pulse(float t, float start, float peak, float end) {
        return t < peak ? ease(t, start, peak) : 1 - ease(t, peak, end);
    }

    /** Return the sampled pose to the floor if a new status interrupts the jump. */
    public void settle(float progress) {
        float remaining = 1 - ease(progress, 0, 1);
        lift *= remaining;
        drift *= remaining;
        tilt *= remaining;
        tail *= remaining;
        feet *= remaining;
        width = 1 + (width - 1) * remaining;
        height = 1 + (height - 1) * remaining;
        shadowSize = 1 + (shadowSize - 1) * remaining;
        shadowOpacity = 1 + (shadowOpacity - 1) * remaining;
    }

    public void sample(float t, boolean attention) {
        float strength = attention ? 0.52f : 1f;
        float crouch = pulse(t, 0, 0.115f, 0.185f);
        float push = pulse(t, 0.125f, 0.195f, 0.31f);
        float land = pulse(t, 0.565f, 0.68f, 0.792f);
        float recover = pulse(t, 0.70f, 0.808f, DURATION);

        // Constant gravity in free flight, soft contact at either end.
        float u = Math.max(0, Math.min(1, (t - 0.17f) / 0.44f));
        float arc = 4 * u * (1 - u);
        float toe = Math.min(1, arc / 0.16f);
        float air = arc * toe * (2 - toe) * strength;
        lift = 0.098f * air;
        drift = -0.011f * air;
        tilt = strength * (0.023f * crouch - 0.058f * pulse(t, 0.12f, 0.354f, 0.568f)
                + 0.031f * pulse(t, 0.438f, 0.63f, 0.776f) - 0.007f * recover);
        tail = strength * (-0.13f * pulse(t, 0.17f, 0.276f, 0.391f)
                + 0.32f * pulse(t, 0.335f, 0.53f, 0.745f) + 0.046f * pulse(t, 0.745f, 0.823f, DURATION));
        feet = strength * pulse(t, 0.19f, 0.393f, 0.592f);
        float compression = strength * (0.064f * crouch - 0.023f * push + 0.066f * land - 0.012f * recover);
        width = 1 + 0.52f * compression;
        height = 1 - compression;
        shadowSize = 1 - 0.36f * air + 0.035f * strength * land;
        shadowOpacity = 1 - 0.67f * air;
        badgeScale = 0.72f + 0.28f * ease(t, 0.17f, 0.38f) + 0.072f * pulse(t, 0.29f, 0.391f, 0.54f);
        badgeOpacity = ease(t, 0.17f, 0.282f);
    }
}
