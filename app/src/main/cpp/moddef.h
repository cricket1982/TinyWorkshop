// TinyWorkshop - module definitions: parameters, ports, value mapping and display text
#pragma once
#include "dsp.h"
#include <string>
#include <vector>
#include <functional>
#include <cstdio>
#include "awfx/awfx.h"

constexpr int MAX_VOICES = 8;
constexpr int MAX_IN = 16;
constexpr int MAX_OUT = 10;
constexpr int MAX_PARAM = 32;
constexpr int TAPE_SLOTS = 8;

// how a 0..1 knob value maps to the real value
enum MapType { M_LIN = 0, M_BIP, M_EXP, M_SEMI, M_INT, M_GAIN, M_CHOICE, M_PATTERN };   // pattern: 16 step bits as an integer

struct ParamDef {
    std::string name;
    float def = 0.5f;
    int type = M_LIN;
    float lo = 0, hi = 1;
    std::string unit;                 // "%", "Hz", "s", "st", "x", "" ...
    std::vector<std::string> choices;
    float l2lo = 0, l2r = 0;          // exp mapping cache
    int awFx = 0, awP = -1;           // Airwindows parameter: value text comes from the effect itself
    bool bipolarKnob() const { return type == M_BIP || type == M_SEMI; }
};

// an input; mod >= 0 means it modulates that parameter through an auto-created attenuverter
struct InDef { std::string name; int mod = -1; };

// Zone: where a module runs. Voice modules are copied once per voice; global modules run once.
enum Zone { Z_VOICE = 0, Z_GLOBAL = 1, Z_VOICE_ONLY = 2, Z_GLOBAL_ONLY = 3 };

struct Module;
struct ModuleDef {
    std::string key, name, cat, help;
    int zone = Z_VOICE;
    std::vector<ParamDef> params;      // user params first, then one attenuverter per mod input
    std::vector<InDef> ins;
    std::vector<std::string> outs;
    std::function<Module *()> make;
    int nUser = 0;
    int modIn[MAX_PARAM];              // param -> input index that modulates it (-1)
    int modAtt[MAX_PARAM];             // param -> attenuverter param index
    bool unique = false;               // only one per patch (Output)
};

inline float mapValue(const ParamDef &d, float v) {
    switch (d.type) {
    case M_EXP: return fexp2(d.l2lo + v * d.l2r);
    case M_INT: return std::floor(d.lo + (d.hi - d.lo) * v + 0.5f);
    case M_GAIN: return v * v * d.hi;
    case M_CHOICE: case M_PATTERN: return v;
    default: return d.lo + (d.hi - d.lo) * v;
    }
}

inline std::string fmtNum(float x, int dec) {
    char b[48];
    snprintf(b, sizeof b, "%.*f", dec, x);
    return b;
}

inline std::string paramTextFor(const ParamDef &d, float v) {
    if (d.awFx) return awfx::paramDisplay(d.awFx, d.awP, v);
    if (d.type == M_PATTERN) {
        int bits = (int)v;
        std::string s;
        for (int i = 0; i < 16; i++) s += ((bits >> i) & 1) ? 'x' : '.';
        return s;
    }
    if (d.type == M_CHOICE) {
        int i = (int)v;
        if (i < 0) i = 0;
        if (i >= (int)d.choices.size()) i = (int)d.choices.size() - 1;
        return i >= 0 ? d.choices[i] : "";
    }
    float x = mapValue(d, v);
    const std::string &u = d.unit;
    if (d.type == M_GAIN) {
        if (x < 1e-4f) return "-inf dB";
        return fmtNum(20.f * std::log10(x), 1) + " dB";
    }
    if (d.type == M_INT && u != "note") return fmtNum(x, 0) + u;
    if (u == "%") return fmtNum(x * 100.f, 0) + "%";
    if (u == "s") {
        if (x < 0.001f) return fmtNum(x * 1000.f, 2) + " ms";
        if (x < 1.f) return fmtNum(x * 1000.f, x < 0.1f ? 1 : 0) + " ms";
        return fmtNum(x, 2) + " s";
    }
    if (u == "Hz") {
        if (x >= 1000.f) return fmtNum(x / 1000.f, 2) + " kHz";
        return fmtNum(x, x < 10.f ? 2 : (x < 100.f ? 1 : 0)) + " Hz";
    }
    if (u == "st") {
        float r = std::floor(x * 10.f + 0.5f) / 10.f;
        return (r > 0 ? "+" : "") + fmtNum(r, std::fabs(r - std::floor(r + 0.5f)) < 0.05f ? 0 : 1) + " st";
    }
    if (u == "ct") return (x > 0 ? "+" : "") + fmtNum(x, 0) + " ct";
    if (u == "x") return fmtNum(x, 2) + "x";
    if (u == "note") {
        static const char *n[12] = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};
        int k = (int)x;
        return n[((k % 12) + 12) % 12];
    }
    if (d.type == M_INT) return fmtNum(x, 0) + u;
    return fmtNum(x, 2) + u;
}

// helpers for building definitions
inline ParamDef pLin(const char *n, float def, float lo = 0, float hi = 1, const char *unit = "%") { ParamDef d; d.name = n; d.def = def; d.type = M_LIN; d.lo = lo; d.hi = hi; d.unit = unit; return d; }
inline ParamDef pBip(const char *n, float def = 0.5f, float lo = -1, float hi = 1, const char *unit = "%") { ParamDef d; d.name = n; d.def = def; d.type = M_BIP; d.lo = lo; d.hi = hi; d.unit = unit; return d; }
inline ParamDef pExp(const char *n, float def, float lo, float hi, const char *unit) { ParamDef d; d.name = n; d.def = def; d.type = M_EXP; d.lo = lo; d.hi = hi; d.unit = unit; return d; }
inline ParamDef pSemi(const char *n, float range, float def = 0.5f) { ParamDef d; d.name = n; d.def = def; d.type = M_SEMI; d.lo = -range; d.hi = range; d.unit = "st"; return d; }
inline ParamDef pInt(const char *n, float def, float lo, float hi, const char *unit = "") { ParamDef d; d.name = n; d.def = def; d.type = M_INT; d.lo = lo; d.hi = hi; d.unit = unit; return d; }
inline ParamDef pGain(const char *n, float def, float maxGain = 1.f) { ParamDef d; d.name = n; d.def = def; d.type = M_GAIN; d.lo = 0; d.hi = maxGain; d.unit = "dB"; return d; }
inline ParamDef pChoice(const char *n, std::vector<std::string> c, int def = 0) { ParamDef d; d.name = n; d.def = (float)def; d.type = M_CHOICE; d.lo = 0; d.hi = (float)c.size() - 1; d.choices = std::move(c); return d; }
inline ParamDef pPattern(const char *n, int bits) { ParamDef d; d.name = n; d.def = (float)bits; d.type = M_PATTERN; d.lo = 0; d.hi = 65535; return d; }
inline InDef in(const char *n, int mod = -1) { InDef d; d.name = n; d.mod = mod; return d; }
// normalized knob position for a real value on an exponential mapping
inline float expN(float x, float lo, float hi) { return clamp01(std::log2(x / lo) / std::log2(hi / lo)); }

const std::vector<ModuleDef> &moduleDefs();
int moduleIndex(const std::string &key);
