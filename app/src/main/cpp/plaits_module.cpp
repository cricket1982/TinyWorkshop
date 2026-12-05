// TinyWorkshop - "Macro Osc": a wrapper around Mutable Instruments Plaits
// (MIT licence, Copyright Emilie Gillet; see third_party/mi/LICENSE files).
#include "module.h"
#include "plaits/dsp/voice.h"
#include <memory>

namespace {

// order shown in the Model menu: the original 16 models, then the 8 added in Plaits 1.2
const int kModelToEngine[24] = {8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 0, 1, 2, 3, 4, 5, 6, 7};

struct MPlaits : Module {
    static constexpr int B = plaits::kBlockSize;
    std::unique_ptr<plaits::Voice> voice;
    std::unique_ptr<char[]> ram;
    plaits::Voice::Frame frames[B];
    float bufOut[B] = {0}, bufAux[B] = {0};
    int idx = B;
    float noteOffset = 0;   // Plaits runs at 48 kHz internally
    Edge gate;
    float trigHold = 0;

    void init(float s) override {
        Module::init(s);
        ram.reset(new char[32768]);
        voice.reset(new plaits::Voice());
        stmlib::BufferAllocator alloc(ram.get(), 32768);
        voice->Init(&alloc);
        noteOffset = 12.f * std::log2(48000.f / s);
    }

    void process(const Ctx &c) override {
        if (idx >= B) {
            idx = 0;
            plaits::Patch pt;
            plaits::Modulations m;
            std::memset(&pt, 0, sizeof pt);
            std::memset(&m, 0, sizeof m);
            int model = std::max(0, std::min(23, this->c(0)));
            pt.engine = kModelToEngine[model];
            pt.note = 60.f + p(1) + p(2) / 100.f + noteOffset;
            pt.harmonics = n(3);
            pt.timbre = n(4);
            pt.morph = n(5);
            pt.frequency_modulation_amount = p(6);
            pt.timbre_modulation_amount = 0;
            pt.morph_modulation_amount = 0;
            pt.decay = pv[7];
            pt.lpg_colour = pv[8];
            m.note = pitchIn(0, c) * 12.f;
            m.frequency_patched = has(1);
            m.frequency = in[1] * 24.f;
            // trigger: the Trig input, or the note's gate in the voice zone ("Plucked")
            bool plucked = this->c(9) == 0;
            if (has(5)) { m.trigger_patched = true; m.trigger = in[5] > 0.5f ? 1.f : 0.f; }
            else if (c.vs && plucked) { m.trigger_patched = true; m.trigger = c.vs->gateOut(); }
            if (has(6)) { m.level_patched = true; m.level = clamp01(in[6]); }
            plaits::Voice::Frame *f = frames;
            voice->Render(pt, m, f, B);
            for (int i = 0; i < B; i++) { bufOut[i] = frames[i].out / -32768.f; bufAux[i] = frames[i].aux / -32768.f; }
        }
        out[0] = bufOut[idx];
        out[1] = bufAux[idx];
        idx++;
    }

    float pitchIn(int k, const Ctx &c) const { return has(k) ? in[k] : (c.vs ? c.vs->voct() : 0.f); }
};

}  // namespace

Module *makePlaits() { return new MPlaits(); }
