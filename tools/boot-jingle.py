#!/usr/bin/env python3
"""Generate the phone's boot jingle as a small, quiet 8-bit-style WAV.

The stock Motorola boot video carries "Hello Moto" at about -0.6 dBFS, which is the
sound the owner does not want. This writes a short ascending arpeggio instead, peaking
near -19 dBFS so it is clearly audible but far quieter than the original.

Kept deliberately simple and dependency-free (stdlib wave only) so it can be rebuilt
anywhere: python3 tools/boot-jingle.py out.wav
"""

import math
import struct
import sys
import wave

SR = 44100
PEAK = 0.11  # fraction of full scale; the stock clip peaks at 1.0

# Bright major arpeggio, then a held octave with a little sparkle on top.
RUN = [523.25, 659.25, 783.99, 1046.50, 1318.51, 1567.98, 2093.00]
STEP = 0.105
HOLD = 0.62


def square(freq, dur, amp, duty=0.25, decay=0.0):
    n = max(1, int(SR * dur))
    out = []
    for i in range(n):
        t = i / SR
        p = (freq * t) % 1.0
        s = amp if p < duty else -amp
        if decay:
            s *= math.exp(-decay * t)
        out.append(s)
    return out


def env(samples, attack=0.004, release=0.02):
    """Short fades so nothing clicks when the speaker comes alive."""
    a = max(1, int(SR * attack))
    r = max(1, int(SR * release))
    n = len(samples)
    for i in range(min(a, n)):
        samples[i] *= i / a
    for i in range(min(r, n)):
        samples[n - 1 - i] *= i / r
    return samples


def main(path):
    buf = [0.0] * int(SR * 0.08)  # tiny lead-in silence

    for i, f in enumerate(RUN):
        last = i == len(RUN) - 1
        dur = HOLD if last else STEP
        voice = square(f, dur, 0.55, duty=0.25, decay=5.0 if last else 0.0)
        voice = env(voice, release=0.01)
        bass = square(f / 2, dur, 0.22, duty=0.5, decay=4.0 if last else 0.0)
        bass = env(bass, release=0.01)
        for j in range(max(len(voice), len(bass))):
            buf.append((voice[j] if j < len(voice) else 0.0)
                       + (bass[j] if j < len(bass) else 0.0))

    # Octave + fifth sparkle over the tail of the last note.
    tail_start = len(buf) - int(SR * HOLD * 0.8)
    for f, amp in ((3135.96, 0.16), (4186.01, 0.10)):
        tone = square(f, HOLD * 0.8, amp, duty=0.25, decay=6.0)
        tone = env(tone, release=0.01)
        for j, s in enumerate(tone):
            if tail_start + j < len(buf):
                buf[tail_start + j] += s

    scale = PEAK / max(abs(s) for s in buf)
    frames = b"".join(struct.pack("<h", int(max(-1.0, min(1.0, s * scale)) * 32767))
                      for s in buf)
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes(frames)
    print("%s: %.2fs, peak %.2f FS" % (path, len(buf) / SR, PEAK))


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "jingle.wav")
