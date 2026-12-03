"""Generates the built-in lesson library in app/src/main/assets/demos/<level>/.

All melodies are public domain (traditional, or composers who died more than
100 years ago). The two-hand arrangements are our own, written for this app.
Track 1 = "Right Hand", track 2 = "Left Hand".

Run:  python3 tools/make_demos.py
"""
import os
import shutil
import struct

PPQ = 480
ROOT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets", "demos")

# ---------------------------------------------------------------- MIDI writing


def vlq(n):
    out = [n & 0x7F]
    n >>= 7
    while n:
        out.insert(0, (n & 0x7F) | 0x80)
        n >>= 7
    return bytes(out)


def track(name, notes, tempo=None, ts=None, shift=0.0):
    """notes: list of (start_beats, length_beats, key, velocity)."""
    ev = []
    if tempo:
        us = int(60_000_000 / tempo)
        ev.append((0, 0, b"\xff\x51\x03" + us.to_bytes(3, "big")))
    if ts:
        num, den = ts
        ev.append((0, 0, b"\xff\x58\x04" + bytes([num, den.bit_length() - 1, 24, 8])))
    notes = [(st + shift, ln, k, v) for st, ln, k, v in notes]
    nb = name.encode()
    ev.append((0, 0, b"\xff\x03" + vlq(len(nb)) + nb))
    for start, length, key, vel in notes:
        on = round(start * PPQ)
        off = max(on + 20, round((start + length) * PPQ) - 10)
        ev.append((on, 2, bytes([0x90, key, vel])))
        ev.append((off, 1, bytes([0x80, key, 0])))
    ev.sort(key=lambda e: (e[0], e[1]))
    data, last = b"", 0
    for t, _, payload in ev:
        data += vlq(t - last) + payload
        last = t
    data += vlq(0) + b"\xff\x2f\x00"
    return b"MTrk" + struct.pack(">I", len(data)) + data


def write(level, title, tempo, rh, lh, ts=(4, 4), shift=0.0):
    """ts: time signature; shift: beats of silence added at the start so a pickup lands before bar 1."""
    os.makedirs(os.path.join(ROOT, level), exist_ok=True)
    tracks = [track("Right Hand", rh, tempo, ts, shift), track("Left Hand", lh, None, None, shift)]
    head = b"MThd" + struct.pack(">IHHH", 6, 1, len(tracks), PPQ)
    with open(os.path.join(ROOT, level, title + ".mid"), "wb") as f:
        f.write(head + b"".join(tracks))


def seq(items, start=0.0, vel=80):
    """items: (key, beats) | (None, beats) for a rest | ((k1, k2, ...), beats) for a chord."""
    out, t = [], start
    for key, beats in items:
        if key is None:
            pass
        elif isinstance(key, tuple):
            for k in key:
                out.append((t, beats, k, vel))
        else:
            out.append((t, beats, key, vel))
        t += beats
    return out


# ---------------------------------------------------------------- note names
_names = {"C": 0, "C#": 1, "Db": 1, "D": 2, "D#": 3, "Eb": 3, "E": 4, "F": 5, "F#": 6, "Gb": 6,
          "G": 7, "G#": 8, "Ab": 8, "A": 9, "A#": 10, "Bb": 10, "B": 11}


def n(name):
    """'C4' -> 60, 'F#5' -> 78"""
    pitch, octave = name[:-1], int(name[-1])
    return 12 * (octave + 1) + _names[pitch]


def notes(spec):
    """'C4:1 D4:0.5 -:1 (C3,E3,G3):2'  ->  seq items"""
    items = []
    for tok in spec.split():
        k, beats = tok.rsplit(":", 1)
        b = float(beats)
        if k == "-":
            items.append((None, b))
        elif k.startswith("("):
            items.append((tuple(n(x) for x in k[1:-1].split(",")), b))
        else:
            items.append((n(k), b))
    return items


def S(spec, start=0.0, vel=80):
    return seq(notes(spec), start, vel)


# ================================================================ EASY

def twinkle():
    a = "C4:1 C4:1 G4:1 G4:1 A4:1 A4:1 G4:2 F4:1 F4:1 E4:1 E4:1 D4:1 D4:1 C4:2 "
    b = "G4:1 G4:1 F4:1 F4:1 E4:1 E4:1 D4:2 " * 2
    lh_a = "C3:4 F3:2 C3:2 F3:2 C3:2 G3:2 C3:2 "
    lh_b = "C3:2 F3:2 C3:2 G2:2 " * 2
    write("easy", "Twinkle Twinkle Little Star", 90, S(a + b + a), S(lh_a + lh_b + lh_a, vel=60))


def mary():
    rh = ("E4:1 D4:1 C4:1 D4:1 E4:1 E4:1 E4:2 D4:1 D4:1 D4:2 E4:1 G4:1 G4:2 "
          "E4:1 D4:1 C4:1 D4:1 E4:1 E4:1 E4:1 E4:1 D4:1 D4:1 E4:1 D4:1 C4:4")
    lh = "C3:4 C3:4 G2:4 C3:4 C3:4 C3:4 G2:4 C3:4"
    write("easy", "Mary Had a Little Lamb", 100, S(rh), S(lh, vel=60))


def frere_jacques():
    rh = ("C4:1 D4:1 E4:1 C4:1 " * 2 + "E4:1 F4:1 G4:2 " * 2 +
          "G4:0.5 A4:0.5 G4:0.5 F4:0.5 E4:1 C4:1 " * 2 + "C4:1 G3:1 C4:2 " * 2)
    lh = "C3:4 " * 8
    write("easy", "Frere Jacques", 100, S(rh), S(lh, vel=55))


def row_row():
    # 6/8 written in quarter-note beats: one bar = 3 beats
    rh = ("C4:1.5 C4:1.5 C4:1 D4:0.5 E4:1.5 E4:1 D4:0.5 E4:1 F4:0.5 G4:3 "
          "C5:0.5 C5:0.5 C5:0.5 G4:0.5 G4:0.5 G4:0.5 E4:0.5 E4:0.5 E4:0.5 C4:0.5 C4:0.5 C4:0.5 "
          "G4:1 F4:0.5 E4:1 D4:0.5 C4:3")
    lh = "C3:3 C3:3 C3:3 C3:3 C3:3 C3:3 G2:3 C3:3"
    write("easy", "Row Row Row Your Boat", 80, S(rh), S(lh, vel=55), ts=(6, 8))


def jingle_bells():
    line_a = "E4:1 E4:1 E4:2 E4:1 E4:1 E4:2 E4:1 G4:1 C4:1.5 D4:0.5 E4:4 F4:1 F4:1 F4:1.5 F4:0.5 F4:1 E4:1 E4:1 E4:0.5 E4:0.5 "
    end1 = "E4:1 D4:1 D4:1 E4:1 D4:2 G4:2 "
    end2 = "G4:1 G4:1 F4:1 D4:1 C4:4"
    rh = line_a + end1 + line_a + end2
    lh = ("C3:4 C3:4 C3:4 C3:4 F3:4 C3:4 G2:4 G2:4 "
          "C3:4 C3:4 C3:4 C3:4 F3:4 C3:4 G2:4 C3:4")
    write("easy", "Jingle Bells", 120, S(rh), S(lh, vel=60))


def ode_to_joy():
    line = "E4:1 E4:1 F4:1 G4:1 G4:1 F4:1 E4:1 D4:1 C4:1 C4:1 D4:1 E4:1 "
    rh = line + "E4:1.5 D4:0.5 D4:2 " + line + "D4:1.5 C4:0.5 C4:2"
    lh = "C3:4 G2:4 C3:4 G2:4 C3:4 G2:4 C3:4 G2:2 C3:2"
    write("easy", "Ode to Joy (Beethoven)", 100, S(rh), S(lh, vel=60))


# ================================================================ MEDIUM

def fur_elise_opening():
    s = 0.5
    rh = notes("E5:.5 D#5:.5 "
               "E5:.5 D#5:.5 E5:.5 B4:.5 D5:.5 C5:.5 "
               "A4:1 -:.5 C4:.5 E4:.5 A4:.5 "
               "B4:1 -:.5 E4:.5 G#4:.5 B4:.5 "
               "C5:1 -:.5 E4:.5 E5:.5 D#5:.5 "
               "E5:.5 D#5:.5 E5:.5 B4:.5 D5:.5 C5:.5 "
               "A4:1 -:.5 C4:.5 E4:.5 A4:.5 "
               "B4:1 -:.5 E4:.5 C5:.5 B4:.5 "
               "A4:3")
    arp_a = "A2:.5 E3:.5 A3:.5 -:1.5 "
    arp_e = "E2:.5 E3:.5 G#3:.5 -:1.5 "
    lh = S(arp_a + arp_e + arp_a + "-:3 " + arp_a + arp_e + "A2:.5 E3:.5 A3:2", start=2 * s + 6 * s, vel=60)
    write("medium", "Fur Elise - opening (Beethoven)", 70, seq(rh), lh, ts=(3, 4), shift=2)


def minuet_in_g():
    a = ("D5:1 G4:.5 A4:.5 B4:.5 C5:.5 D5:1 G4:1 G4:1 "
         "E5:1 C5:.5 D5:.5 E5:.5 F#5:.5 G5:1 G4:1 G4:1 "
         "C5:1 D5:.5 C5:.5 B4:.5 A4:.5 B4:1 C5:.5 B4:.5 A4:.5 G4:.5 ")
    rh = a + "F#4:1 G4:.5 A4:.5 B4:.5 G4:.5 A4:3 " + a + "A4:1 B4:.5 A4:.5 G4:.5 F#4:.5 G4:3"
    lh_a = "(G3,B3):2 A3:1 B3:3 C4:3 B3:3 A3:3 G3:3 "
    lh = lh_a + "D4:1 B3:1 G3:1 D3:3 " + lh_a + "C4:1 D4:1 D3:1 G2:3"
    write("medium", "Minuet in G (Petzold)", 110, S(rh), S(lh, vel=60), ts=(3, 4))


def canon_in_d():
    bass = "D3:2 A2:2 B2:2 F#2:2 G2:2 D2:2 G2:2 A2:2 "
    v1 = "F#5:2 E5:2 D5:2 C#5:2 B4:2 A4:2 B4:2 C#5:2 "
    v2 = "D5:2 C#5:2 B4:2 A4:2 G4:2 F#4:2 G4:2 E4:2 "
    end = "F#4:8"
    rh = v1 + v2 + v1 + end
    lh = bass * 3 + "D3:8"
    write("medium", "Canon in D - theme (Pachelbel)", 70, S(rh), S(lh, vel=60))


def greensleeves():
    a = ("A4:1 C5:2 D5:1 E5:1.5 F5:.5 E5:1 D5:2 B4:1 G4:1.5 A4:.5 B4:1 "
         "C5:2 A4:1 A4:1.5 G#4:.5 A4:1 B4:2 G#4:1 E4:2 ")
    b = ("A4:1 C5:2 D5:1 E5:1.5 F5:.5 E5:1 D5:2 B4:1 G4:1.5 A4:.5 B4:1 "
         "C5:1.5 B4:.5 A4:1 G#4:1.5 F#4:.5 G#4:1 A4:3")
    rh = a + b
    lh = ("-:1 A2:3 C3:3 G2:3 E2:3 A2:3 E2:3 E2:3 E2:2 "
          "-:1 A2:3 C3:3 G2:3 E2:3 A2:1.5 E2:1.5 E2:3 A2:3")
    write("medium", "Greensleeves (Traditional)", 100, S(rh), S(lh, vel=60), ts=(3, 4), shift=2)


# ================================================================ HARD

def bach_prelude_c():
    """Bach, Prelude in C major BWV 846, bars 1-11 plus a closing chord.
    Each bar: two bass notes (held), then the upper three notes broken, played twice."""
    bars = [
        ("C3", "E3", "G3", "C4", "E4"),
        ("C3", "D3", "A3", "D4", "F4"),
        ("B2", "D3", "G3", "D4", "F4"),
        ("C3", "E3", "G3", "C4", "E4"),
        ("C3", "E3", "A3", "E4", "A4"),
        ("C3", "D3", "F#3", "A3", "D4"),
        ("B2", "D3", "G3", "D4", "G4"),
        ("B2", "C3", "E3", "G3", "C4"),
        ("A2", "C3", "E3", "G3", "C4"),
        ("D2", "A2", "D3", "F#3", "C4"),
        ("G2", "B2", "D3", "G3", "B3"),
    ]
    rh, lh = [], []
    t = 0.0
    q = 0.25  # sixteenth note
    for bar in bars:
        b1, b2, u1, u2, u3 = (n(x) for x in bar)
        for half in range(2):
            h = t + half * 2
            lh.append((h, 2, b1, 60))
            lh.append((h + q, 2 - q, b2, 55))
            for i, k in enumerate([u1, u2, u3, u1, u2, u3]):
                rh.append((h + (2 + i) * q, q, k, 75))
        t += 4
    lh += [(t, 4, n("C2"), 60), (t, 4, n("C3"), 60)]
    rh += [(t, 4, k, 70) for k in (n("E3"), n("G3"), n("C4"), n("E4"))]
    write("hard", "Prelude in C - bars 1-11 (Bach)", 72, rh, lh)


def ode_to_joy_chords():
    """Ode to Joy with block chords and a walking left hand."""
    line = "E4:1 E4:1 F4:1 G4:1 G4:1 F4:1 E4:1 D4:1 C4:1 C4:1 D4:1 E4:1 "
    mid = "D4:1 D4:1 E4:1 C4:1 D4:1 E4:.5 F4:.5 E4:1 C4:1 D4:1 E4:.5 F4:.5 E4:1 D4:1 C4:1 D4:1 G3:2 "
    rh = line + "E4:1.5 D4:.5 D4:2 " + line + "D4:1.5 C4:.5 C4:2 " + mid + line + "D4:1.5 C4:.5 C4:2"
    c = "(C3,G3):1 E3:1 (C3,G3):1 E3:1 "
    g = "(G2,F3):1 B2:1 (G2,F3):1 B2:1 "
    lh = (c + g + c + g) * 2 + g + g + g + "(G2,B2,D3):4 " + c + g + c + "G2:2 C3:2"
    write("hard", "Ode to Joy - full with chords (Beethoven)", 112, S(rh), S(lh, vel=60))


# ================================================================ HYMNS & GOSPEL (public domain)

def amazing_grace():
    """New Britain (1829), words John Newton. 3/4 in G."""
    rh = ("D4:1 G4:2 B4:.5 G4:.5 B4:2 A4:1 G4:2 E4:1 D4:2 D4:1 G4:2 B4:.5 G4:.5 B4:2 A4:1 D5:2 B4:1 "
          "D5:1.5 B4:.5 D5:.5 B4:.5 G4:2 D4:1 E4:1.5 G4:.5 G4:.5 E4:.5 D4:2 D4:1 G4:2 B4:.5 G4:.5 "
          "B4:2 A4:1 G4:3")
    lh = ("-:1 (G2,D3):3 (G2,D3):3 (C3,G3):3 (G2,D3):3 (G2,D3):3 (E2,B2):3 (D2,A2):3 "
          "(G2,D3):3 (G2,D3):3 (C3,G3):3 (G2,D3):3 (E2,B2):3 (D2,A2):3 (G2,D3):3")
    write("easy", "Amazing Grace (Hymn)", 80, S(rh), S(lh, vel=55), ts=(3, 4), shift=2)


def silent_night():
    """Franz Gruber (1818). 6/8 in C, one dotted quarter = 1.5 beats."""
    rh = ("G4:1.5 A4:.5 G4:1 E4:3 G4:1.5 A4:.5 G4:1 E4:3 D5:2 D5:1 B4:3 C5:2 C5:1 G4:3 "
          "A4:2 A4:1 C5:1.5 B4:.5 A4:1 G4:1.5 A4:.5 G4:1 E4:3 "
          "A4:2 A4:1 C5:1.5 B4:.5 A4:1 G4:1.5 A4:.5 G4:1 E4:3 "
          "D5:2 D5:1 F5:1.5 D5:.5 B4:1 C5:3 E5:3 C5:1.5 G4:.5 E4:1 G4:1.5 F4:.5 D4:1 C4:6")
    lh = ("(C3,G3):6 (C3,G3):6 (G2,D3):6 (C3,G3):6 (F2,C3):6 (C3,G3):6 (F2,C3):6 (C3,G3):6 "
          "(G2,D3):6 (C3,G3):6 C3:3 G2:3 (C3,G3):6")
    write("easy", "Silent Night (Hymn)", 72, S(rh), S(lh, vel=50), ts=(6, 8))


def saints():
    """Traditional spiritual. 4/4 in C."""
    rh = ("C4:1 E4:1 F4:1 G4:4 -:1 C4:1 E4:1 F4:1 G4:4 -:1 "
          "C4:1 E4:1 F4:1 G4:2 E4:2 C4:2 E4:2 D4:4 -:1 "
          "E4:1 D4:1 C4:3 C4:1 E4:2 G4:1.5 G4:.5 F4:4 "
          "E4:1 F4:1 G4:2 E4:2 C4:2 D4:2 C4:4")
    lh = ("C3:4 C3:4 C3:4 C3:4 C3:4 C3:4 G2:4 G2:4 "
          "C3:4 C3:4 F2:6 C3:6 G2:4 C3:4")
    write("easy", "When the Saints Go Marching In (Gospel)", 120, S(rh), S(lh, vel=55), shift=1)


def joy_to_the_world():
    """Antioch (arr. Lowell Mason, 1839), words Isaac Watts. In D."""
    rh = ("D5:2 C#5:1.5 B4:.5 A4:3 G4:1 F#4:2 E4:2 D4:3 "
          "A4:1 B4:3 B4:1 C#5:3 C#5:1 D5:4 "
          "D5:1 D5:1 C#5:1 B4:1 A4:1 A4:1.5 G4:.5 F#4:1 "
          "D5:1 D5:1 C#5:1 B4:1 A4:1 A4:1.5 G4:.5 F#4:1 "
          "F#4:1 F#4:1 F#4:1 F#4:1 F#4:.5 G4:.5 A4:3 "
          "G4:.5 F#4:.5 E4:1 E4:1 E4:1 E4:.5 F#4:.5 G4:3 "
          "F#4:.5 E4:.5 D4:1 D5:2 B4:1 A4:1.5 G4:.5 F#4:1 G4:1 F#4:2 E4:2 D4:4")
    lh = ("(D3,A3):8 A2:4 D3:3 "
          "G2:4 A2:5 D3:4 "
          "D3:4 G2:2 A2:2 D3:4 G2:2 A2:2 "
          "D3:8 A2:8 "
          "D3:5 G2:4 A2:4 (D2,D3):4")
    write("medium", "Joy to the World (Hymn)", 100, S(rh), S(lh, vel=55))


# ================================================================ EXERCISES

def scale(root_name, octaves=1, sharps_flats=None):
    """Major scale keys from root up `octaves` and back down."""
    steps = [2, 2, 1, 2, 2, 2, 1]
    k = n(root_name)
    up = [k]
    for o in range(octaves):
        for st in steps:
            k += st
            up.append(k)
    return up + up[-2::-1]


def keys_to_notes(keys, beats=1.0, start=0.0, vel=80):
    return [(start + i * beats, beats, k, vel) for i, k in enumerate(keys)]


def exercises():
    five = [n(x) for x in ["C4", "D4", "E4", "F4", "G4", "F4", "E4", "D4"]] * 2 + [n("C4")]
    five_l = [k - 12 for k in five]
    write("easy", "C Position - Right Hand", 90, keys_to_notes(five), [])
    write("easy", "C Position - Left Hand", 90, [], keys_to_notes(five_l, vel=75))
    write("easy", "C Position - Hands Together", 90, keys_to_notes(five), keys_to_notes(five_l, vel=70))

    c = scale("C4")
    write("easy", "C Major Scale - Right Hand", 90, keys_to_notes(c), [])
    write("easy", "C Major Scale - Left Hand", 90, [], keys_to_notes([k - 12 for k in c], vel=75))
    write("medium", "C Major Scale - Hands Together", 100, keys_to_notes(c), keys_to_notes([k - 12 for k in c], vel=70))
    g = scale("G3")
    write("medium", "G Major Scale - Hands Together", 100, keys_to_notes([k + 12 for k in g]), keys_to_notes(g, vel=70))
    f = scale("F4")
    write("medium", "F Major Scale - Hands Together", 100, keys_to_notes(f), keys_to_notes([k - 12 for k in f], vel=70))

    # I - IV - V - I in C, smooth voice leading, twice
    rh = S("(C4,E4,G4):4 (C4,F4,A4):4 (B3,D4,G4):4 (C4,E4,G4):4 " * 2)
    lh = S("C3:4 F2:4 G2:4 C3:4 " * 2, vel=70)
    write("medium", "Chords I-IV-V-I in C", 80, rh, lh)
    # broken chords
    rh = S("C4:1 E4:1 G4:1 E4:1 C4:1 F4:1 A4:1 F4:1 B3:1 D4:1 G4:1 D4:1 C4:1 E4:1 G4:2 ")
    lh = S("C3:4 F2:4 G2:4 C3:4", vel=70)
    write("medium", "Broken Chords in C", 90, rh, lh)

    c2 = scale("C4", 2)
    write("hard", "C Major Scale - 2 Octaves Hands Together", 100,
          keys_to_notes(c2, 0.5), keys_to_notes([k - 12 for k in c2], 0.5, vel=70))
    arps = []
    for chord in (["C4", "E4", "G4"], ["F4", "A4", "C5"], ["G4", "B4", "D5"]):
        ks = [n(x) for x in chord]
        up = ks + [k + 12 for k in ks] + [ks[0] + 24]
        arps += up + up[-2::-1]
    write("hard", "Arpeggios C F G - 2 Octaves", 100, keys_to_notes(arps, 0.5), [])
    chrom = list(range(n("C4"), n("C5") + 1))
    chrom = chrom + chrom[-2::-1]
    write("hard", "Chromatic Scale - Right Hand", 100, keys_to_notes(chrom, 0.5), [])


# title -> (composer / source, category)
META = {
    "Twinkle Twinkle Little Star": ("Traditional", "Kids & Folk"),
    "Mary Had a Little Lamb": ("Traditional", "Kids & Folk"),
    "Frere Jacques": ("Traditional", "Kids & Folk"),
    "Row Row Row Your Boat": ("Traditional", "Kids & Folk"),
    "Jingle Bells": ("James Lord Pierpont", "Kids & Folk"),
    "Ode to Joy (Beethoven)": ("Ludwig van Beethoven", "Classical"),
    "Fur Elise - opening (Beethoven)": ("Ludwig van Beethoven", "Classical"),
    "Minuet in G (Petzold)": ("Christian Petzold", "Classical"),
    "Canon in D - theme (Pachelbel)": ("Johann Pachelbel", "Classical"),
    "Greensleeves (Traditional)": ("Traditional", "Kids & Folk"),
    "Prelude in C - bars 1-11 (Bach)": ("J. S. Bach", "Classical"),
    "Ode to Joy - full with chords (Beethoven)": ("Ludwig van Beethoven", "Classical"),
    "Amazing Grace (Hymn)": ("New Britain, 1829", "Hymns & Gospel"),
    "Silent Night (Hymn)": ("Franz Gruber", "Hymns & Gospel"),
    "When the Saints Go Marching In (Gospel)": ("Traditional spiritual", "Hymns & Gospel"),
    "Joy to the World (Hymn)": ("Antioch, arr. Lowell Mason", "Hymns & Gospel"),
}


EXERCISE_TITLES = [
    "C Position - Right Hand", "C Position - Left Hand", "C Position - Hands Together",
    "C Major Scale - Right Hand", "C Major Scale - Left Hand", "C Major Scale - Hands Together",
    "G Major Scale - Hands Together", "F Major Scale - Hands Together", "Chords I-IV-V-I in C",
    "Broken Chords in C", "C Major Scale - 2 Octaves Hands Together", "Arpeggios C F G - 2 Octaves",
    "Chromatic Scale - Right Hand",
]
for _t in EXERCISE_TITLES:
    META[_t] = ("Practice exercise", "Exercises")


def write_index():
    import json
    entries = []
    for level in ("easy", "medium", "hard"):
        for f in sorted(os.listdir(os.path.join(ROOT, level))):
            title = f[:-4]
            composer, category = META.get(title, ("", "Other"))
            entries.append({"file": f"{level}/{f}", "title": title, "composer": composer,
                            "category": category, "level": level})
    with open(os.path.join(ROOT, "index.json"), "w") as fh:
        json.dump(entries, fh, indent=1)


if __name__ == "__main__":
    if os.path.isdir(ROOT):
        shutil.rmtree(ROOT)
    for fn in [twinkle, mary, frere_jacques, row_row, jingle_bells, ode_to_joy,
               fur_elise_opening, minuet_in_g, canon_in_d, greensleeves,
               bach_prelude_c, ode_to_joy_chords,
               amazing_grace, silent_night, saints, joy_to_the_world, exercises]:
        fn()
    write_index()
    for level in ("easy", "medium", "hard"):
        print(level, sorted(os.listdir(os.path.join(ROOT, level))))
