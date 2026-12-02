package com.yar.sounddetector;

/** Rough, honest guesses about the everyday source of a detected event. */
public final class Classifier {

    public static String sound(float hz, float flatness, boolean hum, float durSec) {
        if (hum) {
            return "Mains hum (50/60 Hz): fridge, transformer, lamp, charger or wiring";
        }
        if (durSec < 0.35f && flatness > 0.25f) {
            return "Short knock or crack: wood/pipes shifting with temperature, a door, something falling";
        }
        if (hz < 30) {
            return "Very low rumble (phone mics are weak here): traffic, wind, building vibration";
        }
        if (flatness > 0.35f) {
            return "Broadband noise: wind, running water, ventilation, distant traffic";
        }
        if (hz < 130) {
            return "Low tone: motor, pump, AC, fridge compressor, pipes";
        }
        if (hz >= 85 && hz <= 1000 && durSec >= 0.5f) {
            return "Possibly voices, TV or music (neighbours, street)";
        }
        if (hz >= 1500 && hz <= 9000) {
            return "High-pitched tone: bird, insect, whistle, device beep";
        }
        if (hz > 14000) {
            return "Very high tone: electronics whine, pest repeller, CRT/charger coil";
        }
        return "Unclear - play the recording to judge it yourself";
    }

    public static String magnetic(float delta) {
        if (Math.abs(delta) > 50) {
            return "Big change: a magnet, speaker or steel object very close to the phone";
        }
        return "An electrical device switched on/off nearby, or metal moved close to the phone";
    }

    private static final String[] NOTES = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};

    /** Musical note name and cents offset, e.g. "A4  +3 cents". */
    public static String note(float f) {
        if (f <= 0) return "";
        double n = 12 * Math.log(f / 440.0) / Math.log(2);
        int r = (int) Math.round(n);
        int cents = (int) Math.round((n - r) * 100);
        int idx = ((r + 9) % 12 + 12) % 12;
        int oct = 4 + Math.floorDiv(r + 9, 12);
        return NOTES[idx] + oct + "   " + (cents >= 0 ? "+" : "") + cents + " cents";
    }
}
