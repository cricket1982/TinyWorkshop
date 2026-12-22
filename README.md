# TinyWorkshop

Build your own synth voice from modules, play it from a touch grid, and record what you play onto a pseudo tape machine.
For Android tablets (landscape). TinyWorkshop combines the patching from TinyRack, the touch grid from TinyTerra, and a loop recorder.

## Pages

- **PLAY**: the TinyTerra grid. Every finger is a voice and sends its own pitch, gate, velocity, X, Y, pressure and slide. The page has up to six knobs from your patch and a row of tape pads.
- **PATCH**: the modular editor. Pan with one finger and zoom with two.
  - **+ Module** opens a browser of colour-coded tiles by category. Hold a tile for help.
  - Give any module its own colour from its menu. Cables take the colour of the module they come from.
  - ↶ / ↷ undo and redo patch edits.
  - Drag from an output (right side) to an input (left side) to connect them.
  - Drag a plugged input away to move or unplug its cable.
  - Hold a title bar or a port for its menu.
- **TAPE**: the loop recorder. It has transport, tempo, tape character, and one lane per loop with its waveform, trim handles, speed, reverse, volume and pan.

**REPEAT** (top bar) retriggers the last note you played on a timer, so you can hear the attack while you edit a patch. Hold it to change the rate or note length, or to turn on latch (the old HOLD).

## Presets

The patch menu lists 54 factory presets by type: starting points, bass, lead, pad, keys, pluck, bell & metal, texture & FX, drums, sequenced, and input & tape. They're dry (no reverb or delay), so they make good starting points. Your own saved patches are under *My patches*.

## Polyphony: the voice zone

A patch is a template for one voice. Each module runs in one of two zones:

- **V (voice):** one copy per finger. Oscillators, envelopes and filters usually go here.
- **G (global):** one copy shared by all voices. Effects, clocks and slow LFOs usually go here.

To move a module between zones, tap the V/G badge in its title bar.

When a voice module feeds a global one, the voices are added together. The editor marks these cables as dashed lines with a Σ on them. A global module feeding a voice module sends the same signal to every voice.

In the voice zone, inputs that you haven't patched fall back to useful defaults:

- **V/Oct** follows the note's pitch.
- **Gate** follows the finger.
- **The Low Pass Gate** opens with the note.
- **The String core** plucks once per note.

So the basic poly voice is just VCO → Filter → Env + VCA → Output. Set the number of voices (1 = mono legato) and the glide on the Patch page.

## Modules

| | |
|---|---|
| Source | Touch, Macros (4 knobs + tilt), VCO, Terra Core (the eight TinyTerra cores), Sampler (WAV or tape loop, tap its waveform to load), Macro Osc (Mutable Instruments Plaits, all 24 models), Noise |
| Mod | Env + VCA (CV for every stage), Function (envelope or LFO up to audio rate), LFO (tempo sync, with its own Level), Chaos, Sample+Hold, Clock, Sequencer, Quantizer, Math |
| Process | Filter (LP/BP/HP/notch), Low Pass Gate, VCA, Mixer, Wavefolder, Ring Mod, Drive + Crush, Comb, Crossfade, Pan |
| Drums | Drum (kick, snare, hats, clap, tom, rim, cowbell), Drum Seq (4 tracks + accent, 16 steps, swing, probability) |
| Airwindows | 280 effects by Chris Johnson (MIT): reverbs, delays, tape, saturation, filters, dynamics, lo-fi, amp sims and more, grouped by their Airwindows category. Every parameter has a CV input. Effects run 16 samples behind their input. |
| I/O | Audio In, Tape Out (plays a loop into the patch), Output |

Some inputs are CV inputs, shown with a violet ring. When you patch one, a depth knob (±) appears on the module.

## Tape

There are eight loop slots. The loop length comes from one of two grids, which you switch between on the Tape page:

- **Free loop:** the first recording sets the loop length. Tap REC to start and tap it again to stop. The tempo is worked out from the length, so synced LFOs and delays follow your loop.
- **Tempo grid:** loops are a set number of bars at the chosen bpm.

Timing:

- **Count-in:** one bar of clicks before the first loop, and before any take recorded while the tape is stopped. With a count-in, the first free loop rounds to whole bars at the count-in tempo. Tap REC near the end and it finishes on the bar line.
- **Shared grid:** every loop sits on one grid, so all the playheads line up.
- **Start timing:** while the tape plays, a new take waits for the next beat, bar or loop (you choose). Tapping just after the line starts straight away. Tap again while it's waiting to cancel.

Recording works like this:

- **REC** records exactly one loop and then plays it back. Each slot can be ¼, ½, 1, 2 or 4 loops long.
- **DUB** layers new sound on top. *Dub keeps* sets how much of the old layer survives each pass.
- **Undo** (in a lane's menu) goes back one step.
- **Sources:** you can record the synth, the audio input, both, or everything. *Everything* resamples the other loops too, so you can bounce them down.

Editing:

- **✎ on a lane** opens the loop editor: the whole loop full width with a grid. Drag to select, or tap to select one grid cell. Then:
  - **Silence**, **Fade in**, **Fade out**, **Reverse**, **−3 dB**, **+3 dB**, **Normalize**;
  - **Stutter**: repeats the first grid cell across the selection;
  - **Copy**, **Paste** and **Fill** (repeats the copied part across the selection).
  
  The loop's length never changes, and the editor has its own undo.

- Trim a loop with the handles.
- Drag the middle of a waveform to slide the loop in time.
- Use ½× or 2× speed and reverse.
- From a lane's menu you can normalize, copy to another slot, export a WAV, or import a WAV (up to 30 s).

Tape character settings (wow, flutter, saturation and age) apply to playback.

Loops are saved automatically and come back when the app restarts.

The audio input needs the microphone permission. A USB interface works too. Each lane's menu can send a loop only into the patch, through a Tape Out module, so you can mangle it.

## Building

Open the folder in Android Studio and run it. Builds also run on GitHub Actions: push a tag like `v0.1` and the APK is attached to a release.

For GitHub builds to install over your Android Studio build, add the same signing secrets as TinyTerra (`SIGNING_KEYSTORE_B64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`). Without them, CI signs with a temporary key.

## Credits

The Macro Osc module is Mutable Instruments Plaits by Emilie Gillet (MIT licence), in `app/src/main/cpp/third_party/mi`.

`test/render.cpp` is a desktop check of the engine. It builds patches, randomly patches every module in both zones, and records and overdubs tape loops:

```
MI=app/src/main/cpp/third_party/mi
g++ -std=c++17 -O2 -DTEST -w -I app/src/main/cpp -I $MI test/render.cpp app/src/main/cpp/engine.cpp app/src/main/cpp/modules.cpp app/src/main/cpp/plaits_module.cpp $(find $MI -name '*.cc') -o test/render && ./test/render
```

## Airwindows
`app/src/main/cpp/third_party/airwindows` holds 280 effects by Chris Johnson (airwindows.com, MIT license),
taken from Paul Walker's airwin2rack (MIT). `tools/gen_airwindows.py` regenerates that folder.
The script also swaps the effects' `long double` maths for `double`: on 64-bit ARM `long double` runs in software and cost more
than most of the effects. Effects sleep after 20 s of silence and wake as soon as sound arrives or a knob moves.
Saved patches that used the old built-in Tape Delay or Reverb load with TapeDelay2 or Galactic in their place.
