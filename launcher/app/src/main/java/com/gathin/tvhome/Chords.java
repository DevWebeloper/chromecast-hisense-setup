package com.gathin.tvhome;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

/**
 * Two-button combos from app_keys entries written "KEY+KEY:target", e.g.
 * "KEYCODE_BUTTON_THUMBL+KEYCODE_BUTTON_THUMBR:wol:a1:b2:c3:d4:e5:f6" (click both sticks of a game controller
 * to wake a PC). The target fires once, when the second button goes down while the first is held. Both buttons
 * are swallowed whenever they are pressed; one pressed and let go on its own, with no combo fired meanwhile, is
 * handed back as a lone press, so it can keep a job of its own ("KEYCODE_BUTTON_THUMBL:mute").
 */
final class Chords {
    private static final Pattern NUMERIC = Pattern.compile("[0-9]{1,4}");
    private static final Pattern NAME = Pattern.compile("KEYCODE_[A-Z0-9_]+");

    private static final class Chord {
        final int a, b;
        final String target;
        boolean fired;

        Chord(int a, int b, String target) {
            this.a = a;
            this.b = b;
            this.target = target;
        }
    }

    private final List<Chord> chords;
    private final Set<Integer> down = new HashSet<>();
    /** Keys held while a combo fired: their release is not a lone press. */
    private final Set<Integer> used = new HashSet<>();

    private Chords(List<Chord> chords) {
        this.chords = chords;
    }

    static Chords parse(Iterable<String> entries, ToIntFunction<String> names) {
        List<Chord> list = new ArrayList<>();
        for (String entry : entries) {
            if (entry == null) continue;
            String[] parts = entry.split(":", 2);
            if (parts.length != 2 || parts[1].trim().isEmpty()) continue;
            String[] keys = parts[0].split("\\+", -1);
            if (keys.length != 2) continue;
            int a = code(keys[0].trim(), names), b = code(keys[1].trim(), names);
            if (a > 0 && b > 0 && a != b) list.add(new Chord(a, b, parts[1].trim()));
        }
        return new Chords(list);
    }

    private static int code(String key, ToIntFunction<String> names) {
        if (NUMERIC.matcher(key).matches()) return Integer.parseInt(key);
        if (NAME.matcher(key).matches()) return names.applyAsInt(key);
        return 0;
    }

    boolean isEmpty() {
        return chords.isEmpty();
    }

    /**
     * Forgets the buttons held. For when a release may never come (the controller went away, the screen went off):
     * a button left "down" would make the other one alone fire the combo, and lose that one's own job.
     */
    void reset() {
        down.clear();
        used.clear();
        for (Chord c : chords) c.fired = false;
    }

    /** True when the key is part of a combo (the caller swallows it); opens a combo this press completes. */
    boolean handle(int keyCode, boolean isDown, int repeatCount, Consumer<String> open) {
        return handle(keyCode, isDown, repeatCount, open, key -> { });
    }

    /** As above; a member key let go without having been part of a fired combo goes to lone. */
    boolean handle(int keyCode, boolean isDown, int repeatCount, Consumer<String> open, IntConsumer lone) {
        boolean member = false;
        for (Chord c : chords) member |= c.a == keyCode || c.b == keyCode;
        if (!member) return false;
        if (isDown) {
            down.add(keyCode);
            if (repeatCount != 0) return true;
            for (Chord c : chords) {
                if (!c.fired && down.contains(c.a) && down.contains(c.b)) {
                    c.fired = true;
                    used.add(c.a);
                    used.add(c.b);
                    open.accept(c.target);
                }
            }
        } else {
            boolean wasDown = down.remove(keyCode);
            if (wasDown && !used.remove(keyCode)) lone.accept(keyCode);
            for (Chord c : chords) if (!down.contains(c.a) && !down.contains(c.b)) c.fired = false;
        }
        return true;
    }
}
