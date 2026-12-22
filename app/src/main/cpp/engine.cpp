// TinyWorkshop - patch engine
#include "engine.h"
#include <chrono>
#include <set>

static double nowSec() { return std::chrono::duration<double>(std::chrono::steady_clock::now().time_since_epoch()).count(); }

static const float kSpread[MAX_VOICES] = {-0.15f, 0.15f, -0.55f, 0.55f, -0.85f, 0.85f, -0.35f, 0.35f};

Engine::Engine(float s) : sr(s) {
    for (auto &x : st) x.store(0.f);
    for (int i = 0; i < MAX_VOICES; i++) voices[i].spread = kSpread[i];
    tape.init(s);
    setSampleRate(s);
    // an empty plan so the audio thread always has one
    auto p = std::make_unique<Plan>();
    p->gen = ++genCounter;
    cur = p.get();
    liveGen.store(p->gen);
    plans.push_back(std::move(p));
}

Engine::~Engine() {
    Plan *p = pending.exchange(nullptr);
    (void)p;   // owned by `plans`
    for (auto &o : oldSamples) delete o.second;
}

void Engine::setSampleRate(float s) {
    sr = s;
    touchC = smoothCoef(0.006f, sr);
    slideC = smoothCoef(0.012f, sr);   // pitch moves from sliding fingers are smoothed a little even with glide off
    dcR_ = 1.f - kTwoPi * 10.f / sr;
    glideCache = -1;
}

// ------------------------------------------------------------------ graph (UI thread)
Node *Engine::makeNode(int id, int type, bool voice) {
    const auto &defs = moduleDefs();
    auto *n = new Node();
    n->id = id;
    n->type = type;
    n->def = &defs[type];
    n->voice = voice;
    n->nInst = voice ? MAX_VOICES : 1;
    n->nParams = (int)n->def->params.size();
    for (int p = 0; p < MAX_PARAM; p++) {
        float d = p < n->nParams ? n->def->params[p].def : 0.f;
        n->target[p].store(d);
        if (p < n->nParams) n->setValue(p, d);
    }
    for (int i = 0; i < n->nInst; i++) {
        Module *m = n->def->make();
        m->D = n->def;
        m->pv = n->pv; m->nv = n->nv; m->mv = n->mv;
        m->sampleRef = &n->sample;
        m->init(sr);
        n->inst[i].reset(m);
    }
    return n;
}

void Engine::setGraph(int n, const int *ids, const int *types, const int *zones, int nCables, const int *cables) {
    std::lock_guard<std::mutex> lk(uiLock);
    const auto &defs = moduleDefs();
    std::set<int> keep;
    for (int i = 0; i < n; i++) {
        int type = types[i];
        if (type < 0 || type >= (int)defs.size()) continue;
        int z = defs[type].zone;
        bool voice = z == Z_VOICE_ONLY ? true : (z == Z_GLOBAL_ONLY ? false : zones[i] == 1);
        keep.insert(ids[i]);
        auto it = nodes.find(ids[i]);
        if (it != nodes.end() && it->second->type == type && it->second->voice == voice) continue;
        Node *nn = makeNode(ids[i], type, voice);
        if (it != nodes.end()) {
            // keep the knob settings when a module moves between zones
            for (int p = 0; p < nn->nParams; p++) { float v = it->second->target[p].load(); nn->target[p].store(v); nn->setValue(p, v); }
            nn->sample.store(it->second->sample.exchange(nullptr));
            graveyard.emplace_back(genCounter + 1, std::move(it->second));
            it->second.reset(nn);
        } else nodes[ids[i]].reset(nn);
    }
    for (auto it = nodes.begin(); it != nodes.end();) {
        if (!keep.count(it->first)) { graveyard.emplace_back(genCounter + 1, std::move(it->second)); it = nodes.erase(it); }
        else ++it;
    }

    // dependency order (Kahn); cables that close a loop read the previous sample
    std::map<int, std::vector<int>> outEdges;
    std::map<int, int> indeg;
    for (auto &kv : nodes) indeg[kv.first] = 0;
    struct Cab { int d, di, s, so; };
    std::vector<Cab> cabs;
    for (int i = 0; i < nCables; i++) {
        Cab c{cables[i * 4], cables[i * 4 + 1], cables[i * 4 + 2], cables[i * 4 + 3]};
        if (!nodes.count(c.d) || !nodes.count(c.s)) continue;
        if (c.di < 0 || c.di >= (int)nodes[c.d]->def->ins.size()) continue;
        if (c.so < 0 || c.so >= (int)nodes[c.s]->def->outs.size()) continue;
        cabs.push_back(c);
        if (c.d != c.s) { outEdges[c.s].push_back(c.d); indeg[c.d]++; }
    }
    std::vector<int> order, ready;
    for (auto &kv : indeg) if (kv.second == 0) ready.push_back(kv.first);
    std::set<int> placed;
    while (order.size() < nodes.size()) {
        if (ready.empty()) {
            // cycle: take the unplaced node with the fewest unresolved inputs
            int best = -1, bd = 1 << 30;
            for (auto &kv : indeg) if (!placed.count(kv.first) && kv.second < bd) { bd = kv.second; best = kv.first; }
            ready.push_back(best);
        }
        int id = ready.front();
        ready.erase(ready.begin());
        if (placed.count(id)) continue;
        placed.insert(id);
        order.push_back(id);
        for (int d : outEdges[id]) if (--indeg[d] == 0 && !placed.count(d)) ready.push_back(d);
    }

    // Airwindows effects that nothing audible listens to get no input: their tail dies away and then they sleep (see MAir).
    // Every other module keeps running, so a sequencer or LFO stays in time while it is unplugged.
    std::set<int> live;
    std::vector<int> walk;
    for (auto &kv : nodes) if (kv.second->def->key == "output" || kv.second->def->key == "drumseq" || kv.second->def->key == "seq") { live.insert(kv.first); walk.push_back(kv.first); }
    while (!walk.empty()) {
        int id = walk.back();
        walk.pop_back();
        for (auto &c : cabs) if (c.d == id && live.insert(c.s).second) walk.push_back(c.s);
    }

    auto plan = std::make_unique<Plan>();
    plan->gen = ++genCounter;
    std::map<int, int> stepOf;
    for (int id : order) {
        Step s;
        s.node = nodes[id].get();
        stepOf[id] = (int)plan->steps.size();
        plan->steps.push_back(s);
        plan->nodes.push_back(s.node);
        if (s.node->def->key == "output") plan->output = s.node;
    }
    for (auto &c : cabs) {
        if (!live.count(c.d) && nodes[c.d]->def->cat == "Airwindows") continue;
        Step &s = plan->steps[stepOf[c.d]];
        Node *src = nodes[c.s].get();
        // one cable per input; if two arrive, the last one wins
        int k = 0;
        while (k < s.nConn && s.conn[k].in != c.di) k++;
        if (k == s.nConn) s.nConn++;
        Conn &cn = s.conn[k];
        cn.in = c.di;
        for (int v = 0; v < MAX_VOICES; v++) cn.from[v] = &src->inst[src->voice ? v : 0]->out[c.so];
        if (s.node->voice) cn.mode = src->voice ? C_SAME : C_G2V;
        else cn.mode = src->voice ? C_V2G : C_SAME;
        s.mask |= 1u << c.di;
        if (cn.mode == C_V2G) plan->v2g.emplace_back(src, c.so);
    }
    Plan *raw = plan.get();
    plans.push_back(std::move(plan));
    pending.store(raw, std::memory_order_release);
    collect();
}

void Engine::collect() {
    int live = liveGen.load(std::memory_order_acquire);
    Plan *pend = pending.load(std::memory_order_acquire);
    // a node removed in plan G is safe once the audio thread runs plan >= G
    graveyard.erase(std::remove_if(graveyard.begin(), graveyard.end(), [&](auto &g) { return g.first <= live; }), graveyard.end());
    plans.erase(std::remove_if(plans.begin(), plans.end(), [&](auto &p) { return p->gen < live && p.get() != pend; }), plans.end());
    // a retired sample may still be read by the audio block that was running; a second is plenty
    double t = nowSec();
    oldSamples.erase(std::remove_if(oldSamples.begin(), oldSamples.end(), [&](auto &o) {
        if (t - o.first < 1.0) return false;
        delete o.second;
        return true;
    }), oldSamples.end());
}

void Engine::setSample(int nodeId, const float *L, const float *R, int n, float sampleRate) {
    SampleData *d = nullptr;
    if (n > 0) {
        d = new SampleData();
        d->l.assign(L, L + n);
        d->r.assign(R ? R : L, (R ? R : L) + n);
        d->n = n;
        d->sr = sampleRate;
    }
    std::lock_guard<std::mutex> lk(uiLock);
    auto it = nodes.find(nodeId);
    if (it == nodes.end()) { delete d; return; }
    SampleData *old = it->second->sample.exchange(d, std::memory_order_acq_rel);
    if (old) oldSamples.emplace_back(nowSec(), old);
    collect();
}

float Engine::nodeOut(int nodeId, int o) {
    std::lock_guard<std::mutex> lk(uiLock);
    auto it = nodes.find(nodeId);
    if (it == nodes.end() || o < 0 || o >= MAX_OUT) return 0.f;
    return it->second->inst[0]->out[o];
}

void Engine::setParam(int nodeId, int p, float v) {
    std::lock_guard<std::mutex> lk(uiLock);
    auto it = nodes.find(nodeId);
    if (it == nodes.end() || p < 0 || p >= it->second->nParams) return;
    it->second->target[p].store(v, std::memory_order_relaxed);
}

// ------------------------------------------------------------------ tape (UI thread side)
void Engine::tapeCmd(int cmd, int slot, float a, float b) {
    if (slot >= 0 && slot < TAPE_SLOTS && (cmd == TC_REC || cmd == TC_DUB)) {
        std::lock_guard<std::mutex> lk(uiLock);
        int state = (int)st[ST_SLOT0 + slot * ST_SLOT_N].load();
        tape.ensure(slot);
        // keep the current take for Undo before it gets replaced (Rec) or layered (Dub)
        if (cmd == TC_REC && state != T_REC && state != T_DUB && state != T_ARMED) tape.snapshot(slot, true);
        if (cmd == TC_DUB && state == T_PLAY) tape.snapshot(slot, false);
    }
    push({Event::TAPE, cmd, (float)slot, a, b, 0, 0, 0});
}

void Engine::tapeFill(int s, const float *L, const float *R, int n, float phase) {
    if (s < 0 || s >= TAPE_SLOTS || n <= 0) return;
    {
        std::lock_guard<std::mutex> lk(uiLock);
        tape.ensure(s);
        tape.snapshot(s, true);
        TapeSlot &t = tape.slot[s];
        n = std::min(n, t.cap);
        std::memcpy(t.buf[0], L, sizeof(float) * n);
        std::memcpy(t.buf[1], R ? R : L, sizeof(float) * n);
    }
    push({Event::TAPE, TC_LOADED, (float)s, (float)n, phase, 0, 0, 0});
}

int Engine::tapeRead(int s, int ch, int start, int n, float *dst) {
    if (s < 0 || s >= TAPE_SLOTS) return 0;
    TapeSlot &t = tape.slot[s];
    float *b = t.buf[ch & 1];
    int len = tapeLen(s);
    if (!b || start >= len) return 0;
    n = std::min(n, len - start);
    std::memcpy(dst, b + start, sizeof(float) * n);
    return n;
}

int Engine::tapeLen(int s) {
    if (s < 0 || s >= TAPE_SLOTS) return 0;
    int state = (int)st[ST_SLOT0 + s * ST_SLOT_N].load();
    return state == T_EMPTY ? 0 : (int)st[ST_SLOT0 + s * ST_SLOT_N + 1].load();
}

// ------------------------------------------------------------------ events
void Engine::push(const Event &e) {
    std::lock_guard<std::mutex> lk(pushLock);
    int h = qHead.load(std::memory_order_relaxed);
    int nx = (h + 1) % QN;
    if (nx == qTail.load(std::memory_order_acquire)) return;
    queue[h] = e;
    qHead.store(nx, std::memory_order_release);
}

int Engine::findVoice(int id) {
    for (int i = 0; i < MAX_VOICES; i++) if (voices[i].active && voices[i].touchId == id) return i;
    return -1;
}

void Engine::killVoice(int vi) {
    VoiceState &v = voices[vi];
    v.active = v.gate = false;
    v.touchId = -1;
    v.quiet = 0;
    if (cur) for (Node *n : cur->nodes) if (n->voice) n->inst[vi]->reset();
}

void Engine::startVoice(int vi, int id, const Event &e, bool legato) {
    VoiceState &v = voices[vi];
    v.touchId = id;
    v.age = ++ageCounter;
    v.pitchT = e.pitch;
    v.tx = e.x; v.ty = e.y; v.tz = e.z; v.tvel = e.vel; v.tslide = 0;
    if (legato) { v.gate = true; return; }
    if (!v.active) {
        v.pitch = e.pitch;
        v.x = e.x; v.y = e.y; v.z = e.z; v.slide = 0;
        v.retrig = 0;
    } else {
        v.retrig = (int)(0.002f * sr) + 1;   // stolen: drop the gate briefly so envelopes restart
        if (glide.load() <= 0.0005f) v.pitch = e.pitch;
    }
    v.vel = e.vel;
    v.gate = true;
    v.notes++;
    v.trigLeft = (int)(0.002f * sr) + 1 + v.retrig;
    Rng r((uint32_t)(ageCounter * 2654435761u + vi));
    v.rnd = r.next();
    v.quiet = 0;
    v.active = true;
}

void Engine::handle(const Event &e) {
    int mv = voiceCount.load();
    switch (e.type) {
    case Event::ON: {
        if (mv == 1) {
            int k = 0;
            for (int i = 0; i < monoN; i++) if (monoIds[i] != e.id) { monoIds[k] = monoIds[i]; monoPitch[k] = monoPitch[i]; k++; }
            monoN = k;
            if (monoN == MONO_STACK) { for (int i = 1; i < MONO_STACK; i++) { monoIds[i - 1] = monoIds[i]; monoPitch[i - 1] = monoPitch[i]; } monoN--; }
            monoIds[monoN] = e.id; monoPitch[monoN] = e.pitch; monoN++;
            for (int i = 1; i < MAX_VOICES; i++) if (voices[i].active) voices[i].gate = false;
            startVoice(0, e.id, e, voices[0].active && voices[0].gate);
        } else {
            int pick = -1;
            for (int i = 0; i < mv && pick < 0; i++) if (!voices[i].active) pick = i;
            if (pick < 0) for (int i = 0; i < mv; i++) if (!voices[i].gate && (pick < 0 || voices[i].age < voices[pick].age)) pick = i;
            if (pick < 0) for (int i = 0; i < mv; i++) if (pick < 0 || voices[i].age < voices[pick].age) pick = i;
            startVoice(pick, e.id, e, false);
        }
        break;
    }
    case Event::MOVE: {
        for (int i = 0; i < monoN; i++) if (monoIds[i] == e.id) monoPitch[i] = e.pitch;
        int vi = findVoice(e.id);
        if (vi < 0) break;
        VoiceState &v = voices[vi];
        v.pitchT = e.pitch;
        v.tx = e.x; v.ty = e.y; v.tz = e.z; v.tvel = e.vel; v.tslide = e.slide;
        break;
    }
    case Event::OFF: {
        int k = 0;
        for (int i = 0; i < monoN; i++) if (monoIds[i] != e.id) { monoIds[k] = monoIds[i]; monoPitch[k] = monoPitch[i]; k++; }
        monoN = k;
        int vi = findVoice(e.id);
        if (vi < 0) break;
        if (mv == 1 && vi == 0 && monoN > 0) {
            voices[0].touchId = monoIds[monoN - 1];   // fall back to the previous held note (legato)
            voices[0].pitchT = monoPitch[monoN - 1];
            break;
        }
        voices[vi].gate = false;
        voices[vi].touchId = -1 - voices[vi].touchId;   // released: no longer matches touch events
        break;
    }
    case Event::PANIC:
        monoN = 0;
        for (int i = 0; i < MAX_VOICES; i++) killVoice(i);
        break;
    case Event::TAPE: {
        int slot = (int)e.pitch;
        bool ok = slot >= 0 && slot < TAPE_SLOTS;
        switch (e.id) {
        case TC_REC: if (ok) tape.rec(slot); break;
        case TC_DUB: if (ok) tape.dub(slot); break;
        case TC_STOPREC: if (ok) { tape.stopRec(slot); if (tape.slot[slot].state == T_DUB) tape.slot[slot].state = T_PLAY; } break;
        case TC_CLEAR: if (ok) tape.clear(slot); break;
        case TC_UNDO: if (ok) tape.undoSlot(slot); break;
        case TC_LOADED:
            if (ok) {
                TapeSlot &t = tape.slot[slot];
                t.undoState = t.state == T_REC ? T_EMPTY : t.state; t.undoLen = t.len; t.hasUndo = t.undoState != T_EMPTY;
                tape.loaded(slot, (int)e.vel, e.x);
            }
            break;
        case TC_STOP: tape.transport(0); break;
        case TC_PLAY: tape.transport(1); break;
        case TC_RESTART: tape.transport(2); break;
        case TC_CLEARALL: tape.clearAll(); break;
        }
        break;
    }
    }
}

// ------------------------------------------------------------------ audio
void Engine::process(float *out, const float *inBuf, int frames) {
    auto t0 = std::chrono::steady_clock::now();
    Plan *np = pending.exchange(nullptr, std::memory_order_acq_rel);
    if (np) {
        cur = np;
        // cables may have moved: unplugged inputs read 0 from here on (the sample loop only writes plugged ones)
        for (Step &s : np->steps)
            for (int i = 0; i < s.node->nInst; i++) {
                Module *m = s.node->inst[i].get();
                std::memset(m->in, 0, sizeof m->in);
                m->cmask = s.mask;
            }
        liveGen.store(np->gen, std::memory_order_release);
    }
    Plan &P = *cur;
    int mv = voiceCount.load(std::memory_order_relaxed);
    for (int i = mv; i < MAX_VOICES; i++) if (voices[i].active) killVoice(i);

    float g = glide.load(std::memory_order_relaxed);
    if (g != glideCache) { glideCache = g; glideC = g <= 0.0005f ? 1.f : smoothCoef(g, sr); }

    Ctx gctx;
    gctx.sr = sr; gctx.isr = 1.f / sr; gctx.tr = &tr;
    gctx.tiltX = tiltX.load(std::memory_order_relaxed);
    gctx.tiltY = tiltY.load(std::memory_order_relaxed);
    gctx.tapeOut = tape.outs; gctx.tapePhase = tape.phases; gctx.tapeOn = tape.ons;
    Ctx vctx[MAX_VOICES];
    for (int v = 0; v < MAX_VOICES; v++) { vctx[v] = gctx; vctx[v].vs = &voices[v]; }
    float inFrame[2] = {0, 0};
    gctx.audioIn = inFrame;
    for (int v = 0; v < MAX_VOICES; v++) vctx[v].audioIn = inFrame;

    const int SUB = 32;
    float monitor = tape.P(TP_MONITOR) > 0.5f ? 1.f : 0.f;
    float inGain = tape.P(TP_INGAIN);
    int srcMode = (int)tape.P(TP_SOURCE);
    float voiceLevel[MAX_VOICES] = {0};
    int activeList[MAX_VOICES], nAct = 0;

    for (int pos = 0; pos < frames; pos += SUB) {
        int n = std::min(SUB, frames - pos);
        // events
        int t = qTail.load(std::memory_order_relaxed);
        while (t != qHead.load(std::memory_order_acquire)) {
            handle(queue[t]);
            t = (t + 1) % QN;
            qTail.store(t, std::memory_order_release);
        }
        // knob values
        for (Node *nd : P.nodes)
            for (int p = 0; p < nd->nParams; p++) {
                float v = nd->target[p].load(std::memory_order_relaxed);
                if (v != nd->pv[p]) nd->setValue(p, v);
            }

        nAct = 0;
        for (int v = 0; v < mv; v++) if (voices[v].active) activeList[nAct++] = v;
        for (int v = 0; v < MAX_VOICES; v++) voiceLevel[v] = 0;

        for (int k = 0; k < n; k++) {
            int f = pos + k;
            // voices: glide and touch smoothing
            for (int a = 0; a < nAct; a++) {
                VoiceState &v = voices[activeList[a]];
                v.pitch += (v.pitchT - v.pitch) * std::min(glideC, slideC);
                v.x += (v.tx - v.x) * touchC; v.y += (v.ty - v.y) * touchC; v.z += (v.tz - v.z) * touchC;
                v.slide += (v.tslide - v.slide) * touchC;
                v.vel += (v.tvel - v.vel) * touchC;
                if (v.retrig > 0) v.retrig--;
                if (v.trigLeft > 0) v.trigLeft--;
            }
            // transport
            tr.bpm = tape.bpmEff;
            tr.playing = tape.playing;
            tr.beatInc = tape.bpmEff / 60.f / sr;
            tr.beat = tape.beat();
            tr.freeBeat += tr.beatInc;
            if (tr.freeBeat > 1e6) tr.freeBeat -= 1e6;
            // input
            if (inBuf) {
                inFrame[0] = inBuf[f * 2] * inGain;
                inFrame[1] = inBuf[f * 2 + 1] * inGain;
                inPeak = std::max(inPeak, std::max(std::fabs(inFrame[0]), std::fabs(inFrame[1])));
            } else inFrame[0] = inFrame[1] = 0;

            tape.read();

            // the patch
            for (auto &s : P.steps) {
                Node *nd = s.node;
                if (nd->voice) {
                    for (int a = 0; a < nAct; a++) {
                        int vi = activeList[a];
                        Module *m = nd->inst[vi].get();
                        for (int i = 0; i < s.nConn; i++) m->in[s.conn[i].in] = *s.conn[i].from[vi];
                        m->process(vctx[vi]);
                    }
                } else {
                    Module *m = nd->inst[0].get();
                    for (int i = 0; i < s.nConn; i++) {
                        const Conn &c = s.conn[i];
                        if (c.mode == C_V2G) {
                            float sum = 0;
                            for (int a = 0; a < nAct; a++) sum += *c.from[activeList[a]];
                            m->in[c.in] = sum;
                        } else m->in[c.in] = *c.from[0];
                    }
                    m->process(gctx);
                }
            }
            // how loud is each voice (decides when a released voice can sleep)
            for (auto &vg : P.v2g)
                for (int a = 0; a < nAct; a++) {
                    int vi = activeList[a];
                    voiceLevel[vi] = std::max(voiceLevel[vi], std::fabs(vg.first->inst[vi]->out[vg.second]));
                }

            float sL = 0, sR = 0;
            if (P.output) { sL = P.output->inst[0]->out[0]; sR = P.output->inst[0]->out[1]; }
            if (!std::isfinite(sL) || !std::isfinite(sR)) { sL = sR = 0; }

            float recL, recR;
            switch (srcMode) {
            case 0: recL = sL; recR = sR; break;
            case 1: recL = inFrame[0]; recR = inFrame[1]; break;
            case 3: recL = sL + inFrame[0] + tape.mixL; recR = sR + inFrame[1] + tape.mixR; break;
            default: recL = sL + inFrame[0]; recR = sR + inFrame[1]; break;
            }
            tape.write(recL, recR);

            float L = sL + tape.mixL + inFrame[0] * monitor + tape.clickOut;
            float R = sR + tape.mixR + inFrame[1] * monitor + tape.clickOut;
            // DC blocker and a soft limiter
            float yL = L - dcXL + dcR_ * dcL; dcXL = L; dcL = yL;
            float yR = R - dcXR + dcR_ * dcR; dcXR = R; dcR = yR;
            if (!std::isfinite(dcL)) dcL = dcXL = 0;
            if (!std::isfinite(dcR)) dcR = dcXR = 0;
            yL = softclip(yL); yR = softclip(yR);
            out[f * 2] = yL;
            out[f * 2 + 1] = yR;
            peak = std::max(peak, std::max(std::fabs(yL), std::fabs(yR)));
        }
        // let released voices sleep once they are silent
        for (int a = 0; a < nAct; a++) {
            int vi = activeList[a];
            VoiceState &v = voices[vi];
            v.level = voiceLevel[vi];
            if (v.gate) { v.quiet = 0; continue; }
            if (voiceLevel[vi] < 2e-4f) v.quiet += n; else v.quiet = 0;
            if (v.quiet > (int)(0.12f * sr)) killVoice(vi);
        }
    }

    double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    float load = (float)(secs * sr / std::max(1, frames));
    cpuLoad += (load - cpuLoad) * 0.05f;

    // status for the UI
    int act = 0;
    for (int v = 0; v < MAX_VOICES; v++) act += voices[v].active;
    st[0].store(cpuLoad); st[1].store((float)act); st[2].store(peak); st[3].store((float)mv);
    st[4].store(tape.playing ? 1.f : 0.f); st[5].store(tape.loopPhase());
    st[6].store((float)tape.framesPerLoop() / sr); st[7].store(tape.bpmEff); st[8].store((float)tape.beat());
    st[9].store(inPeak); st[10].store(tape.masterLen > 0 || (int)tape.P(TP_MODE) == 1 ? 1.f : 0.f);
    bool def = false;
    for (auto &s : tape.slot) def |= s.defining;
    st[11].store(def ? 1.f : 0.f);
    st[12].store(inBuf ? 1.f : 0.f);
    st[13].store(tape.countLeft > 0 ? (float)std::ceil(tape.countLeft / (60.0 / tape.countBpm * sr)) : 0.f);
    peak *= 0.9f; inPeak *= 0.9f;
    for (int i = 0; i < TAPE_SLOTS; i++) {
        TapeSlot &t = tape.slot[i];
        int b = ST_SLOT0 + i * ST_SLOT_N;
        st[b].store((float)t.state);
        st[b + 1].store((float)(t.state == T_REC ? (t.defining ? t.written : t.len) : t.len));
        st[b + 2].store(t.state == T_REC ? (t.defining ? 0.f : (float)t.written / std::max(1, t.len)) : t.phase);
        st[b + 3].store(t.level);
        st[b + 4].store(t.hasUndo ? 1.f : 0.f);
        st[b + 5].store(t.state == T_REC ? (float)t.written / sr : 0.f);
        st[b + 6].store(t.on);
        st[b + 7].store(t.defining ? 1.f : 0.f);
    }
}

void Engine::status(float *o) {
    for (int i = 0; i < STATUS_N; i++) o[i] = st[i].load(std::memory_order_relaxed);
    std::lock_guard<std::mutex> lk(uiLock);
    collect();
}
