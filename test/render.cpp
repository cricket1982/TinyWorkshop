// Desktop check of the engine: builds patches, plays notes, records tape loops, checks for NaN/silence and times it.
// g++ -std=c++17 -O2 -I app/src/main/cpp test/render.cpp app/src/main/cpp/engine.cpp app/src/main/cpp/modules.cpp -o test/render
#include "engine.h"
#include "cores.h"
#include <cstdio>
#include <chrono>
#include <random>

static void wav(const char *path, const std::vector<float> &d, int sr) {
    FILE *f = fopen(path, "wb");
    if (!f) return;
    int n = (int)d.size(); int bytes = n * 2;
    auto w32 = [&](int v) { fwrite(&v, 4, 1, f); };
    auto w16 = [&](short v) { fwrite(&v, 2, 1, f); };
    fwrite("RIFF", 1, 4, f); w32(36 + bytes); fwrite("WAVEfmt ", 1, 8, f); w32(16); w16(1); w16(2); w32(sr); w32(sr * 4); w16(4); w16(16);
    fwrite("data", 1, 4, f); w32(bytes);
    for (float x : d) w16((short)(std::max(-1.f, std::min(1.f, x)) * 32000));
    fclose(f);
}

struct G {
    std::vector<int> ids, types, zones, cab;
    int add(const char *key, int zone = -1) {
        int t = moduleIndex(key);
        if (t < 0) { printf("no module %s\n", key); exit(1); }
        int id = (int)ids.size() + 1;
        ids.push_back(id); types.push_back(t);
        int z = moduleDefs()[t].zone;
        zones.push_back(zone >= 0 ? zone : (z == Z_VOICE || z == Z_VOICE_ONLY) ? 1 : 0);
        return id;
    }
    void cable(int src, int so, int dst, int di) { cab.insert(cab.end(), {dst, di, src, so}); }
    void send(Engine &e) { e.setGraph((int)ids.size(), ids.data(), types.data(), zones.data(), (int)cab.size() / 4, cab.data()); }
};

static int fails = 0;

static double run(Engine &e, std::vector<float> &out, int sr, float seconds, bool notes, const float *inSig = nullptr) {
    int block = 192, total = (int)(sr * seconds);
    out.assign((size_t)total * 2, 0.f);
    std::vector<float> in(block * 2);
    double secs = 0;
    for (int pos = 0, blk = 0; pos + block <= total; pos += block, blk++) {
        float t = (float)pos / sr;
        if (notes) for (int k = 0; k < 6; k++) {
            int onB = (int)(k * 0.15f * sr / block);
            if (blk == onB) e.noteOn(k, 48 + k * 4, 0.5f + 0.08f * k, 0.5f, 0.3f, 0.4f);
            if (blk > onB && blk % 4 == 0) e.touch(k, 48 + k * 4, 0.7f, 0.5f + 0.4f * std::sin(t * 3 + k), 0.5f + 0.5f * std::sin(t * 1.3f + k), 0.5f + 0.5f * std::sin(t * 2.f), 0.f);
            if (blk == (int)(1.6f * sr / block) + k) e.noteOff(k);
        }
        for (int i = 0; i < block; i++) { float x = inSig ? inSig[i] : 0.3f * std::sin(kTwoPi * 220.f * (pos + i) / sr); in[i * 2] = x; in[i * 2 + 1] = x; }
        auto t0 = std::chrono::steady_clock::now();
        e.process(&out[pos * 2], in.data(), block);
        secs += std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    }
    return secs / seconds * 100.0;
}

static void check(const char *name, const std::vector<float> &out, double cpu, float minRms = 0.003f) {
    double rms = 0, pk = 0; bool nan = false;
    for (float x : out) { if (!std::isfinite(x)) nan = true; rms += x * x; pk = std::max(pk, (double)std::fabs(x)); }
    rms = std::sqrt(rms / std::max<size_t>(1, out.size()));
    bool bad = nan || rms < minRms || rms > 0.8;
    fails += bad;
    printf("%-28s rms %.3f peak %.3f cpu %5.1f%% %s\n", name, rms, pk, cpu, bad ? "  <-- CHECK" : "");
}

int main() {
    const int sr = 48000;
    waves().build();
    const auto &defs = moduleDefs();
    printf("%d modules\n", (int)defs.size());

    // 1. classic poly voice
    {
        Engine e(sr);
        G g;
        int touch = g.add("touch"), vco = g.add("vco"), vcf = g.add("vcf"), env = g.add("env"), pan = g.add("pan"), rv = g.add("aw.Galactic"), out = g.add("output");
        g.cable(vco, 2, vcf, 0);
        g.cable(touch, 5, vcf, 1);
        g.cable(vcf, 0, env, 2);
        g.cable(env, 2, pan, 0);
        g.cable(pan, 0, rv, 0); g.cable(pan, 1, rv, 1);
        g.cable(rv, 0, out, 0); g.cable(rv, 1, out, 1);
        g.send(e);
        std::vector<float> o;
        double cpu = run(e, o, sr, 4, true);
        float s[Engine::STATUS_N]; e.status(s);
        check("poly saw voice", o, cpu);
        printf("   voices active at end: %d\n", (int)s[1]);
        wav("test/out_poly.wav", o, sr);
    }
    // 2. every module, in both zones, randomly patched (stress / NaN hunt)
    {
        std::mt19937 rng(7);
        for (int trial = 0; trial < 6; trial++) {
            Engine e(sr);
            G g;
            std::vector<int> nodes;
            int touch = g.add("touch");
            nodes.push_back(touch);
            for (int t = 0; t < (int)defs.size(); t++) {
                if (defs[t].key == "touch" || defs[t].key == "output") continue;
                int zone = -1;
                if (defs[t].zone == Z_VOICE || defs[t].zone == Z_GLOBAL) zone = (int)(rng() % 2);
                nodes.push_back(g.add(defs[t].key.c_str(), zone));
            }
            int out = g.add("output");
            for (size_t i = 1; i < nodes.size(); i++) {
                const ModuleDef &d = defs[g.types[i]];
                for (int k = 0; k < (int)d.ins.size(); k++) {
                    if (rng() % 3 == 0) continue;
                    int si = (int)(rng() % nodes.size());
                    const ModuleDef &sd = defs[g.types[si]];
                    if (sd.outs.empty()) continue;
                    g.cable(nodes[si], (int)(rng() % sd.outs.size()), nodes[i], k);
                }
            }
            int fold = nodes[1 + rng() % (nodes.size() - 1)];
            (void)fold;
            g.cable(nodes[2], 0, out, 0);   // vco/core-ish
            int mix = 0;
            for (size_t i = 0; i < nodes.size(); i++) if (defs[g.types[i]].key == "mix") mix = nodes[i];
            g.cable(mix, 0, out, 1);
            g.send(e);
            // random knob values
            for (size_t i = 0; i < nodes.size(); i++) {
                const ModuleDef &d = defs[g.types[i]];
                for (int p = 0; p < (int)d.params.size(); p++) {
                    float v = (rng() % 1000) / 1000.f;
                    if (d.params[p].type == M_CHOICE) v = (float)(rng() % d.params[p].choices.size());
                    e.setParam(nodes[i], p, v);
                }
            }
            e.setTapeParam(TP_SOURCE, 3);
            e.tapeCmd(TC_REC, 0);
            std::vector<float> o;
            double cpu = run(e, o, sr, 3, true);
            e.tapeCmd(TC_REC, 0);
            std::vector<float> o2;
            run(e, o2, sr, 1, false);
            bool nan = false;
            for (float x : o) nan |= !std::isfinite(x);
            for (float x : o2) nan |= !std::isfinite(x);
            fails += nan;
            printf("random patch %d (%d modules) cpu %5.1f%% %s\n", trial, (int)nodes.size() + 1, cpu, nan ? "NaN <-- CHECK" : "ok");
            // rebuild graph a few times while running (cable changes must not crash)
            for (int r = 0; r < 5; r++) {
                if (!g.cab.empty()) g.cab.resize(g.cab.size() - 4 * std::min<size_t>(g.cab.size() / 4, 3));
                if (r == 3) { g.zones[3] ^= 1; g.ids.erase(g.ids.begin() + 5); g.types.erase(g.types.begin() + 5); g.zones.erase(g.zones.begin() + 5); }
                g.send(e);
                run(e, o2, sr, 0.2f, r % 2 == 0);
            }
        }
    }
    // 3. tape: free mode, first loop sets the length, second slot, overdub, undo
    {
        Engine e(sr);
        G g;
        int touch = g.add("touch"), core = g.add("core"), env = g.add("env"), out = g.add("output");
        g.cable(core, 0, env, 2); g.cable(env, 2, out, 0);
        (void)touch;
        g.send(e);
        e.setParam(core, 0, 3);   // string
        e.setTapeParam(TP_COUNTIN, 0);
        e.setTapeParam(TP_QUANT, 0);
        std::vector<float> o;
        e.tapeCmd(TC_REC, 0);
        run(e, o, sr, 2.f, true);
        e.tapeCmd(TC_REC, 0);    // stop: loop = 2 s
        run(e, o, sr, 0.5f, false);
        float s[Engine::STATUS_N]; e.status(s);
        int b = Engine::ST_SLOT0;
        printf("tape slot1 state %d len %.2fs loop %.2fs bpm %.1f\n", (int)s[b], s[b + 1] / sr, s[6], s[7]);
        if ((int)s[b] != T_PLAY || std::fabs(s[b + 1] / sr - 2.f) > 0.05f) { printf("  <-- CHECK tape length\n"); fails++; }
        // slot 2 at 2x length from the input
        e.setSlotParam(1, SP_MULT, 3);
        e.setTapeParam(TP_SOURCE, 1);
        e.tapeCmd(TC_REC, 1);
        run(e, o, sr, 4.2f, false);
        e.status(s);
        printf("tape slot2 state %d len %.2fs\n", (int)s[b + 8], s[b + 9] / sr);
        if ((int)s[b + 8] != T_PLAY || std::fabs(s[b + 9] / sr - 4.f) > 0.05f) { printf("  <-- CHECK slot 2\n"); fails++; }
        e.setTapeParam(TP_SOURCE, 0);
        e.tapeCmd(TC_DUB, 0);
        run(e, o, sr, 2.f, true);
        e.tapeCmd(TC_DUB, 0);
        run(e, o, sr, 4.f, false);
        check("tape playback (2 loops)", o, 0.0);
        wav("test/out_tape.wav", o, sr);
        e.tapeCmd(TC_UNDO, 0);
        run(e, o, sr, 0.1f, false);
        e.status(s);
        printf("after undo: slot1 state %d hasUndo %d\n", (int)s[b], (int)s[b + 4]);
        // reverse, half speed, trimmed
        e.setSlotParam(0, SP_REV, 1); e.setSlotParam(0, SP_SPEED, 0); e.setSlotParam(0, SP_START, 0.2f); e.setSlotParam(0, SP_END, 0.7f);
        run(e, o, sr, 2.f, false);
        check("tape reverse half-speed trim", o, 0.0);
        e.tapeCmd(TC_CLEAR, 0); e.tapeCmd(TC_CLEAR, 1);
        run(e, o, sr, 0.1f, false);
        e.status(s);
        printf("after clear: have loop %d\n", (int)s[10]);
        if ((int)s[10] != 0) { printf("  <-- CHECK clear resets the loop length\n"); fails++; }
    }
    // 4. tempo mode + sequencer + clock sync
    {
        Engine e(sr);
        G g;
        int seq = g.add("seq"), vco = g.add("vco", 0), env = g.add("env", 0), dl = g.add("aw.TapeDelay2"), out = g.add("output");
        g.cable(seq, 0, vco, 0); g.cable(seq, 1, env, 0); g.cable(vco, 3, env, 2);
        g.cable(env, 2, dl, 0); g.cable(dl, 0, out, 0); g.cable(dl, 1, out, 1);
        g.send(e);
        e.setTapeParam(TP_MODE, 1); e.setTapeParam(TP_BPM, 100); e.setTapeParam(TP_BARS, 1); e.setTapeParam(TP_COUNTIN, 0);
        e.setParam(dl, 1, 0.4f);   // TapeDelay2 regen
        e.tapeCmd(TC_REC, 2);
        std::vector<float> o;
        double cpu = run(e, o, sr, 3.f, false);
        float s[Engine::STATUS_N]; e.status(s);
        int b = Engine::ST_SLOT0 + 2 * Engine::ST_SLOT_N;
        printf("tempo mode: loop %.3fs (expect 2.4) slot3 state %d len %.3fs\n", s[6], (int)s[b], s[b + 1] / sr);
        if (std::fabs(s[6] - 2.4f) > 0.01f || (int)s[b] != T_PLAY) { printf("  <-- CHECK tempo loop\n"); fails++; }
        check("global sequencer mono synth", o, cpu);
        wav("test/out_seq.wav", o, sr);
    }
    // 4b. count-in, bar snapping, quantized starts on the shared grid
    {
        Engine e(sr);
        G g;
        int touch = g.add("touch"), vco = g.add("vco"), env = g.add("env"), out = g.add("output");
        (void)touch;
        g.cable(vco, 2, env, 2); g.cable(env, 2, out, 0);
        g.send(e);
        e.setTapeParam(TP_BPM, 120); e.setTapeParam(TP_COUNTIN, 1); e.setTapeParam(TP_QUANT, 2);
        std::vector<float> o;
        float s[Engine::STATUS_N];
        e.tapeCmd(TC_REC, 0);
        run(e, o, sr, 1.0f, false);
        e.status(s);
        printf("count-in: beats left %d, slot1 state %d (expect 4 = armed)\n", (int)s[13], (int)s[Engine::ST_SLOT0]);
        if ((int)s[Engine::ST_SLOT0] != T_ARMED || s[13] < 1) { printf("  <-- CHECK count-in\n"); fails++; }
        run(e, o, sr, 1.0f + 3.1f, true);   // finish the 2 s count-in, then play 3.1 s
        e.tapeCmd(TC_REC, 0);                 // stop: should run on to 2 bars = 4 s
        run(e, o, sr, 1.2f, false);
        e.status(s);
        printf("first loop with count-in: len %.3fs (expect 4.000) bpm %.1f state %d\n", s[Engine::ST_SLOT0 + 1] / sr, s[7], (int)s[Engine::ST_SLOT0]);
        if (std::fabs(s[Engine::ST_SLOT0 + 1] / sr - 4.f) > 0.001f || std::fabs(s[7] - 120.f) > 0.01f) { printf("  <-- CHECK bar snap\n"); fails++; }
        // second loop pressed mid-bar: waits for the bar line, then the playheads match
        run(e, o, sr, 0.7f, false);
        e.tapeCmd(TC_REC, 1);
        run(e, o, sr, 0.1f, false);
        e.status(s);
        int st1 = (int)s[Engine::ST_SLOT0 + Engine::ST_SLOT_N];
        printf("slot2 after pressing mid-bar: state %d (expect 4 = armed)\n", st1);
        if (st1 != T_ARMED) { printf("  <-- CHECK quantized start\n"); fails++; }
        run(e, o, sr, 5.5f, true);
        e.status(s);
        float p0 = s[Engine::ST_SLOT0 + 2], p1 = s[Engine::ST_SLOT0 + Engine::ST_SLOT_N + 2];
        printf("playheads: slot1 %.4f slot2 %.4f (state %d)\n", p0, p1, (int)s[Engine::ST_SLOT0 + Engine::ST_SLOT_N]);
        if (std::fabs(p0 - p1) > 0.002f || (int)s[Engine::ST_SLOT0 + Engine::ST_SLOT_N] != T_PLAY) { printf("  <-- CHECK grid sync\n"); fails++; }
        // cancel while armed keeps the old take
        e.tapeCmd(TC_REC, 1);
        run(e, o, sr, 0.05f, false);
        e.tapeCmd(TC_REC, 1);
        run(e, o, sr, 0.05f, false);
        e.status(s);
        printf("re-arm then cancel: slot2 state %d len %.2fs\n", (int)s[Engine::ST_SLOT0 + Engine::ST_SLOT_N], s[Engine::ST_SLOT0 + Engine::ST_SLOT_N + 1] / sr);
        if ((int)s[Engine::ST_SLOT0 + Engine::ST_SLOT_N] != T_PLAY) { printf("  <-- CHECK cancel\n"); fails++; }
    }
    // 4c. sampler and LFO level
    {
        Engine e(sr);
        G g;
        int touch = g.add("touch"), smp = g.add("sampler"), lfo = g.add("lfo", 0), out = g.add("output");
        (void)touch;
        g.cable(smp, 0, out, 0); g.cable(smp, 1, out, 1);
        g.send(e);
        std::vector<float> l(sr / 2), r(sr / 2);
        for (int i = 0; i < (int)l.size(); i++) { l[i] = 0.5f * std::sin(kTwoPi * 261.63f * i / 44100.f); r[i] = l[i]; }
        e.setSample(smp, l.data(), r.data(), (int)l.size(), 44100.f);
        std::vector<float> o;
        double cpu = run(e, o, sr, 2.f, true);
        check("sampler (6 voices)", o, cpu);
        e.setParam(smp, 4, 2);   // loop
        run(e, o, sr, 2.f, true);
        check("sampler loop", o, 0.0);
        e.setSample(smp, nullptr, nullptr, 0, 44100.f);
        run(e, o, sr, 0.5f, true);
        // LFO level 0 -> silent output when patched straight out
        G g2;
        g2.ids = g.ids; g2.types = g.types; g2.zones = g.zones;
        g2.cable(lfo, 0, out, 0);
        g2.send(e);
        e.setParam(lfo, 4, 0.f);
        run(e, o, sr, 0.3f, false);
        double pk = 0; for (size_t i = o.size() / 2; i < o.size(); i++) pk = std::max(pk, (double)std::fabs(o[i]));
        printf("LFO at level 0: peak %.5f\n", pk);
        if (pk > 0.001) { printf("  <-- CHECK LFO level\n"); fails++; }
    }
    // 4d. drum sequencer driving all drum types
    {
        Engine e(sr);
        G g;
        int seq = g.add("drumseq"), mx = g.add("mix", 0), out = g.add("output");
        int drums[8];
        for (int t = 0; t < 8; t++) {
            drums[t] = g.add("drum", 0);
            g.cable(seq, t % 4, drums[t], 0);
            g.cable(seq, 4, drums[t], 1);
        }
        for (int t = 0; t < 4; t++) g.cable(drums[t], 0, mx, t);
        g.send(e);
        for (int t = 0; t < 8; t++) e.setParam(drums[t], 0, (float)t);
        // second mixer for the other four
        G g2 = g;
        int mx2 = g2.add("mix", 0);
        for (int t = 4; t < 8; t++) g2.cable(drums[t], 0, mx2, t - 4);
        g2.cable(mx, 0, out, 0); g2.cable(mx2, 0, out, 1);
        g2.send(e);
        for (int t = 0; t < 8; t++) e.setParam(drums[t], 0, (float)t);
        e.setParam(seq, 3, (float)0xFFFF); e.setParam(seq, 7, 0.4f);
        std::vector<float> o;
        double cpu = run(e, o, sr, 4.f, false);
        check("drum seq + 8 drum types", o, cpu);
        wav("test/out_drums.wav", o, sr);
        // each drum alone makes sound
        for (int t = 0; t < 8; t++) {
            Engine e2(sr);
            G g3;
            int sq = g3.add("drumseq"), d = g3.add("drum", 0), o3 = g3.add("output");
            g3.cable(sq, 0, d, 0); g3.cable(d, 0, o3, 0);
            g3.send(e2);
            e2.setParam(d, 0, (float)t);
            e2.setParam(sq, 0, (float)0xFFFF);
            std::vector<float> oo;
            run(e2, oo, sr, 1.f, false);
            char nm[40]; snprintf(nm, sizeof nm, "  drum type %d", t);
            check(nm, oo, 0.0, 0.002f);
        }
        printf("drum seq step out: %.3f\n", e.nodeOut(seq, 5));
    }
    // 4e. Macro Osc: every model, plucked by notes, and CPU for 8 voices
    {
        int bad = 0;
        for (int model = 0; model < 24; model++) {
            Engine e(sr);
            G g;
            int touch = g.add("touch"), pl = g.add("plaits"), out = g.add("output");
            (void)touch;
            g.cable(pl, 0, out, 0); g.cable(pl, 1, out, 1);
            g.send(e);
            e.setParam(pl, 0, (float)model);
            std::vector<float> o;
            double cpu = run(e, o, sr, 1.6f, true);
            double rms = 0; bool nan = false;
            for (float x : o) { nan |= !std::isfinite(x); rms += x * x; }
            rms = std::sqrt(rms / o.size());
            if (nan || rms < 0.002) { bad++; printf("  macro osc model %2d rms %.4f %s  <-- CHECK\n", model, rms, nan ? "NaN" : ""); }
            else printf("  macro osc model %2d rms %.3f cpu %.1f%%\n", model, rms, cpu);
            if (model == 0) wav("test/out_plaits_va.wav", o, sr);
            if (model == 11) wav("test/out_plaits_string.wav", o, sr);
        }
        fails += bad;
        Engine e(sr);
        G g;
        int touch = g.add("touch"), pl = g.add("plaits"), out = g.add("output");
        (void)touch;
        g.cable(pl, 0, out, 0);
        g.send(e);
        e.setParam(pl, 0, 18.f);   // 6-op FM, the heaviest
        e.setParam(pl, 9, 1.f);    // drone: all voices keep running
        for (int k = 0; k < 8; k++) e.noteOn(k, 40 + k * 3, 0.8f, 0.5f, 0.5f, 0.5f);
        std::vector<float> o((size_t)sr * 2 * 2);
        auto t0 = std::chrono::steady_clock::now();
        for (int pos = 0; pos + 192 <= sr * 2; pos += 192) e.process(&o[pos * 2], nullptr, 192);
        double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        check("macro osc 6-op FM x 8 voices", o, secs / 2.0 * 100.0);
    }
    // 5. CPU: 8 voices of a heavier patch
    {
        Engine e(sr);
        G g;
        int touch = g.add("touch"), c1 = g.add("core"), c2 = g.add("vco"), fn = g.add("func"), f = g.add("vcf"), lpg = g.add("lpg"), cmb = g.add("comb"), pan = g.add("pan");
        int dl = g.add("aw.TapeDelay2"), rv = g.add("aw.Galactic"), out = g.add("output");
        g.cable(c2, 0, c1, 4); g.cable(fn, 1, c1, 1); g.cable(touch, 6, f, 1);
        g.cable(c1, 0, f, 0); g.cable(f, 0, cmb, 0); g.cable(cmb, 0, lpg, 0); g.cable(lpg, 0, pan, 0);
        g.cable(pan, 0, dl, 0); g.cable(pan, 1, dl, 1); g.cable(dl, 0, rv, 0); g.cable(dl, 1, rv, 1); g.cable(rv, 0, out, 0); g.cable(rv, 1, out, 1);
        g.send(e);
        e.setParam(fn, 4, 2); e.setParam(fn, 5, 1); e.setParam(fn, 0, 0.1f); e.setParam(fn, 1, 0.1f);
        std::vector<float> o;
        int block = 192;
        for (int k = 0; k < 8; k++) e.noteOn(k, 40 + k * 5, 0.8f, 0.5f, 0.5f, 0.5f);
        o.assign(sr * 2 * 2, 0);
        auto t0 = std::chrono::steady_clock::now();
        for (int pos = 0; pos + block <= sr * 2; pos += block) e.process(&o[pos * 2], nullptr, block);
        double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        check("8 voices heavy patch", o, secs / 2.0 * 100.0);
        wav("test/out_heavy.wav", o, sr);
    }
    printf("%s (%d problems)\n", fails ? "FAILED" : "all good", fails);
    return fails;
}
