"""Generates the demo MIDI files in app/src/main/assets/demos.

Public-domain melodies, simple two-hand arrangements:
track 1 = "Right Hand", track 2 = "Left Hand". Run: python3 tools/make_demos.py
"""
import os
import struct

PPQ = 480
OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets", "demos")


def vlq(n):
    out = [n & 0x7F]
    n >>= 7
    while n:
        out.insert(0, (n & 0x7F) | 0x80)
        n >>= 7
    return bytes(out)


def track(name, notes, tempo=None):
    """notes: list of (start_beats, length_beats, key, velocity)."""
    ev = []
    if tempo:
        us = int(60_000_000 / tempo)
        ev.append((0, 0, b"\xff\x51\x03" + us.to_bytes(3, "big")))
    nb = name.encode()
    ev.append((0, 0, b"\xff\x03" + vlq(len(nb)) + nb))
    for start, length, key, vel in notes:
        on = round(start * PPQ)
        off = round((start + length) * PPQ) - 10
        ev.append((on, 2, bytes([0x90, key, vel])))
        ev.append((off, 1, bytes([0x80, key, 0])))
    ev.sort(key=lambda e: (e[0], e[1]))
    data, last = b"", 0
    for t, _, payload in ev:
        data += vlq(t - last) + payload
        last = t
    data += vlq(0) + b"\xff\x2f\x00"
    return b"MTrk" + struct.pack(">I", len(data)) + data


def write(fname, tempo, rh, lh):
    tracks = [track("Right Hand", rh, tempo), track("Left Hand", lh)]
    head = b"MThd" + struct.pack(">IHHH", 6, 1, len(tracks), PPQ)
    with open(os.path.join(OUT, fname), "wb") as f:
        f.write(head + b"".join(tracks))


def seq(items, start=0.0, vel=80):
    """items: list of (key or None for rest, beats)."""
    out, t = [], start
    for key, beats in items:
        if key is not None:
            out.append((t, beats, key, vel))
        t += beats
    return out


C3, D3, E3, F3, G3, A3 = 48, 50, 52, 53, 55, 57
G2 = 43
C4, D4, E4, F4, G4, A4, B4 = 60, 62, 64, 65, 67, 69, 71

# ---- Twinkle Twinkle Little Star (4/4) ----
phrase_a = [(C4, 1), (C4, 1), (G4, 1), (G4, 1), (A4, 1), (A4, 1), (G4, 2),
            (F4, 1), (F4, 1), (E4, 1), (E4, 1), (D4, 1), (D4, 1), (C4, 2)]
phrase_b = [(G4, 1), (G4, 1), (F4, 1), (F4, 1), (E4, 1), (E4, 1), (D4, 2)] * 2
rh = seq(phrase_a + phrase_b + phrase_a)
lh_a = [(C3, 4), (F3, 2), (C3, 2), (F3, 2), (C3, 2), (G3, 2), (C3, 2)]
lh_b = [(C3, 2), (F3, 2), (C3, 2), (G2, 2)] * 2
lh = seq(lh_a + lh_b + lh_a, vel=60)
write("1 - Twinkle Twinkle Little Star.mid", 90, rh, lh)

# ---- Ode to Joy (Beethoven, 4/4) ----
line1 = [(E4, 1), (E4, 1), (F4, 1), (G4, 1), (G4, 1), (F4, 1), (E4, 1), (D4, 1),
         (C4, 1), (C4, 1), (D4, 1), (E4, 1)]
end1 = [(E4, 1.5), (D4, 0.5), (D4, 2)]
end2 = [(D4, 1.5), (C4, 0.5), (C4, 2)]
rh = seq(line1 + end1 + line1 + end2)
lh = seq([(C3, 4), (G2, 4), (C3, 4), (G2, 4),
          (C3, 4), (G2, 4), (C3, 4), (G2, 2), (C3, 2)], vel=60)
write("2 - Ode to Joy.mid", 100, rh, lh)

# ---- Fur Elise, opening (Beethoven, 3/8) ----
E5, Ds5, D5, C5, B4_, A4_, Gs4 = 76, 75, 74, 72, 71, 69, 68
A2, E2, Gs3 = 45, 40, 56
s = 0.5  # one sixteenth note = half a beat (beat = eighth note here)
rh_items = [(E5, s), (Ds5, s),                                   # pickup
            (E5, s), (Ds5, s), (E5, s), (B4_, s), (D5, s), (C5, s),   # m1
            (A4_, 2 * s), (None, s), (C4, s), (E4, s), (A4_, s),      # m2
            (B4_, 2 * s), (None, s), (E4, s), (Gs4, s), (B4_, s),     # m3
            (C5, 2 * s), (None, s), (E4, s), (E5, s), (Ds5, s),       # m4
            (E5, s), (Ds5, s), (E5, s), (B4_, s), (D5, s), (C5, s),   # m5
            (A4_, 2 * s), (None, s), (C4, s), (E4, s), (A4_, s),      # m6
            (B4_, 2 * s), (None, s), (E4, s), (C5, s), (B4_, s),      # m7
            (A4_, 6 * s)]                                             # m8
rh = seq(rh_items)
m = 2 * s + 6 * s  # start of m2 (after pickup + m1)
arp_a = [(A2, s), (E3, s), (A3, s), (None, 3 * s)]
arp_e = [(E2, s), (E3, s), (Gs3, s), (None, 3 * s)]
lh = seq(arp_a + arp_e + arp_a + [(None, 6 * s)] + arp_a + arp_e + [(A2, s), (E3, s), (A3, 4 * s)],
         start=m, vel=60)
write("3 - Fur Elise (opening).mid", 70, rh, lh)
print("ok", sorted(os.listdir(OUT)))
