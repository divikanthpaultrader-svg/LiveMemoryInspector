#include <jni.h>
#include <capstone/capstone.h>
#include <elf.h>
#include <fcntl.h>
#include <unistd.h>
#include <atomic>
#include <chrono>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

using std::string;
using std::vector;
#define U(x) ((unsigned long long)(x))

static string fmt(const char* f, ...) {
    char b[1024]; va_list a; va_start(a, f); vsnprintf(b, sizeof b, f, a); va_end(a); return b;
}
static bool readFile(const string& p, vector<uint8_t>& out) {
    FILE* f = fopen(p.c_str(), "rb"); if (!f) return false;
    fseek(f, 0, SEEK_END); long n = ftell(f); fseek(f, 0, SEEK_SET);
    if (n <= 0) { fclose(f); return false; }
    out.resize(n); size_t r = fread(out.data(), 1, n, f); fclose(f);
    return r == (size_t)n;
}

struct Elf {
    vector<uint8_t> d; Elf64_Ehdr eh{}; vector<Elf64_Phdr> ph; vector<Elf64_Shdr> sh; string err;
    bool load(const string& p) {
        if (!readFile(p, d)) { err = "cannot read " + p; return false; }
        if (d.size() < sizeof(Elf64_Ehdr) || memcmp(d.data(), ELFMAG, SELFMAG)) { err = "not an ELF file"; return false; }
        if (d[EI_CLASS] != ELFCLASS64) { err = "only ELF64 supported"; return false; }
        if (d[EI_DATA] != ELFDATA2LSB) { err = "only little-endian supported"; return false; }
        memcpy(&eh, d.data(), sizeof eh);
        if (eh.e_phoff) for (size_t i = 0; i < eh.e_phnum; i++) {
            uint64_t o = eh.e_phoff + i * sizeof(Elf64_Phdr); if (o + sizeof(Elf64_Phdr) > d.size()) break;
            Elf64_Phdr q; memcpy(&q, &d[o], sizeof q); ph.push_back(q);
        }
        if (eh.e_shoff) for (size_t i = 0; i < eh.e_shnum; i++) {
            uint64_t o = eh.e_shoff + i * sizeof(Elf64_Shdr); if (o + sizeof(Elf64_Shdr) > d.size()) break;
            Elf64_Shdr q; memcpy(&q, &d[o], sizeof q); sh.push_back(q);
        }
        return true;
    }
    string cstr(uint64_t off) const {
        if (off >= d.size()) return "?";
        size_t e = off; while (e < d.size() && d[e] && e - off < 400) e++;
        return string((const char*)&d[off], e - off);
    }
    bool va2off(uint64_t va, uint64_t& off) const {
        for (auto& p : ph) if (p.p_type == PT_LOAD && va >= p.p_vaddr && va < p.p_vaddr + p.p_filesz) { off = p.p_offset + (va - p.p_vaddr); return true; }
        return false;
    }
    bool off2va(uint64_t off, uint64_t& va) const {
        for (auto& p : ph) if (p.p_type == PT_LOAD && off >= p.p_offset && off < p.p_offset + p.p_filesz) { va = p.p_vaddr + (off - p.p_offset); return true; }
        return false;
    }
    uint64_t base() const {
        uint64_t b = ~0ull; for (auto& p : ph) if (p.p_type == PT_LOAD && p.p_vaddr < b) b = p.p_vaddr;
        return b == ~0ull ? 0 : b;
    }
    string secName(size_t i) const {
        if (eh.e_shstrndx >= sh.size() || i >= sh.size()) return "?";
        return cstr(sh[eh.e_shstrndx].sh_offset + sh[i].sh_name);
    }
};

static const char* machName(int m) {
    switch (m) { case 183: return "AArch64"; case 40: return "ARM (32-bit)"; case 62: return "x86-64"; case 3: return "x86"; case 243: return "RISC-V"; default: return "other"; }
}
static const char* ptName(uint32_t t) {
    switch (t) {
        case PT_NULL: return "NULL"; case PT_LOAD: return "LOAD"; case PT_DYNAMIC: return "DYNAMIC"; case PT_INTERP: return "INTERP";
        case PT_NOTE: return "NOTE"; case PT_PHDR: return "PHDR"; case PT_TLS: return "TLS";
        case 0x6474e550: return "EH_FRAME"; case 0x6474e551: return "GNU_STACK"; case 0x6474e552: return "GNU_RELRO";
        default: return "OTHER";
    }
}
static const char* shName(uint32_t t) {
    switch (t) { case 1: return "PROGBITS"; case 2: return "SYMTAB"; case 3: return "STRTAB"; case 4: return "RELA"; case 5: return "HASH";
        case 6: return "DYNAMIC"; case 7: return "NOTE"; case 8: return "NOBITS"; case 9: return "REL"; case 11: return "DYNSYM"; default: return "OTHER"; }
}
static const char* relName(uint32_t t) {
    switch (t) { case 257: return "ABS64"; case 1025: return "GLOB_DAT"; case 1026: return "JUMP_SLOT"; case 1027: return "RELATIVE";
        case 1028: return "TLS_DTPMOD"; case 1029: return "TLS_DTPREL"; case 1030: return "TLS_TPREL"; case 1031: return "TLSDESC"; default: return "OTHER"; }
}

static string symAt(const Elf& x, size_t symSec, uint64_t idx) {
    if (idx == 0) return "-";
    if (symSec >= x.sh.size()) return "?";
    auto& s = x.sh[symSec]; uint64_t o = s.sh_offset + idx * sizeof(Elf64_Sym);
    if (o + sizeof(Elf64_Sym) > x.d.size() || s.sh_link >= x.sh.size()) return "?";
    Elf64_Sym sy; memcpy(&sy, &x.d[o], sizeof sy);
    return x.cstr(x.sh[s.sh_link].sh_offset + sy.st_name);
}

static string elfReport(const string& path) {
    Elf x; if (!x.load(path)) return "ERROR: " + x.err;
    auto& h = x.eh; std::ostringstream o;
    o << "== ELF IDENTIFICATION ==\n";
    o << fmt("file : %s\nsize : %llu bytes\n", path.c_str(), U(x.d.size()));
    o << fmt("class: ELF64  endian: little  osabi: %d  abiver: %d\n", x.d[EI_OSABI], x.d[EI_ABIVERSION]);
    const char* ty = h.e_type == ET_DYN ? "DYN (shared object/PIE)" : h.e_type == ET_EXEC ? "EXEC" : h.e_type == ET_REL ? "REL" : h.e_type == ET_CORE ? "CORE" : "other";
    o << fmt("type : %s\narch : %s (e_machine=%d)\nentry: 0x%llx\n", ty, machName(h.e_machine), h.e_machine, U(h.e_entry));
    o << fmt("image base: 0x%llx  phnum=%zu shnum=%zu\n", U(x.base()), x.ph.size(), x.sh.size());

    o << "\n== PROGRAM HEADERS ==\n";
    for (size_t i = 0; i < x.ph.size(); i++) {
        auto& p = x.ph[i];
        o << fmt("[%2zu] %-10s off=%llx va=%llx fsz=%llx msz=%llx %c%c%c al=%llx\n", i, ptName(p.p_type), U(p.p_offset), U(p.p_vaddr),
                 U(p.p_filesz), U(p.p_memsz), (p.p_flags & PF_R) ? 'R' : '-', (p.p_flags & PF_W) ? 'W' : '-', (p.p_flags & PF_X) ? 'X' : '-', U(p.p_align));
    }

    o << "\n== SECTION HEADERS ==\n";
    if (x.sh.empty()) o << "(none: section headers stripped)\n";
    for (size_t i = 0; i < x.sh.size(); i++) {
        auto& s = x.sh[i];
        o << fmt("[%2zu] %-18.18s %-9s va=%llx off=%llx sz=%llx\n", i, x.secName(i).c_str(), shName(s.sh_type), U(s.sh_addr), U(s.sh_offset), U(s.sh_size));
    }

    o << "\n== DYNAMIC DEPENDENCIES ==\n";
    uint64_t strVA = 0; vector<Elf64_Dyn> dyn;
    for (auto& p : x.ph) if (p.p_type == PT_DYNAMIC && p.p_offset + p.p_filesz <= x.d.size())
        for (uint64_t k = 0; k + sizeof(Elf64_Dyn) <= p.p_filesz; k += sizeof(Elf64_Dyn)) {
            Elf64_Dyn dd; memcpy(&dd, &x.d[p.p_offset + k], sizeof dd);
            if (dd.d_tag == DT_NULL) break; dyn.push_back(dd);
            if (dd.d_tag == DT_STRTAB) strVA = dd.d_un.d_ptr;
        }
    uint64_t strOff = 0; bool hasStr = strVA && x.va2off(strVA, strOff); int nd = 0;
    for (auto& dd : dyn) {
        if (!hasStr) break;
        if (dd.d_tag == DT_NEEDED) { o << "NEEDED " << x.cstr(strOff + dd.d_un.d_val) << "\n"; nd++; }
        if (dd.d_tag == DT_SONAME) o << "SONAME " << x.cstr(strOff + dd.d_un.d_val) << "\n";
    }
    if (!nd) o << "(none)\n";

    vector<string> imp, exp; bool hasSymtab = false;
    for (auto& s : x.sh) {
        if (s.sh_type == SHT_SYMTAB) hasSymtab = true;
        if (s.sh_type != SHT_DYNSYM || s.sh_link >= x.sh.size()) continue;
        uint64_t so = x.sh[s.sh_link].sh_offset; size_t n = s.sh_size / sizeof(Elf64_Sym);
        for (size_t i = 1; i < n; i++) {
            uint64_t eo = s.sh_offset + i * sizeof(Elf64_Sym); if (eo + sizeof(Elf64_Sym) > x.d.size()) break;
            Elf64_Sym sy; memcpy(&sy, &x.d[eo], sizeof sy);
            string nm = x.cstr(so + sy.st_name); if (nm.empty()) continue;
            if (sy.st_shndx == SHN_UNDEF) imp.push_back(nm);
            else { int b = ELF64_ST_BIND(sy.st_info); if (b == STB_GLOBAL || b == STB_WEAK) exp.push_back(fmt("%s @0x%llx", nm.c_str(), U(sy.st_value))); }
        }
    }
    o << fmt("\n== IMPORTED SYMBOLS (%zu) ==\n", imp.size());
    for (size_t i = 0; i < imp.size() && i < 150; i++) o << imp[i] << "\n";
    o << fmt("\n== EXPORTED SYMBOLS (%zu) ==\n", exp.size());
    for (size_t i = 0; i < exp.size() && i < 150; i++) o << exp[i] << "\n";

    o << "\n== RELOCATIONS ==\n"; int shown = 0;
    for (size_t si = 0; si < x.sh.size(); si++) {
        auto& s = x.sh[si];
        if (s.sh_type == SHT_REL) o << fmt("%s: %zu REL entries\n", x.secName(si).c_str(), (size_t)(s.sh_size / sizeof(Elf64_Rel)));
        if (s.sh_type != SHT_RELA) continue;
        size_t n = s.sh_size / sizeof(Elf64_Rela);
        o << fmt("%s: %zu RELA entries\n", x.secName(si).c_str(), n);
        for (size_t i = 0; i < n && shown < 40; i++, shown++) {
            uint64_t ro = s.sh_offset + i * sizeof(Elf64_Rela); if (ro + sizeof(Elf64_Rela) > x.d.size()) break;
            Elf64_Rela r; memcpy(&r, &x.d[ro], sizeof r);
            o << fmt("  off=%llx %-10s sym=%s add=%llx\n", U(r.r_offset), relName(ELF64_R_TYPE(r.r_info)), symAt(x, s.sh_link, ELF64_R_SYM(r.r_info)).c_str(), U(r.r_addend));
        }
    }
    if (x.sh.empty()) o << "(no section headers; relocations not listed)\n";

    o << "\n== STRIPPED? ==\n";
    o << (hasSymtab ? "NO (.symtab present)\n" : "YES (no .symtab; only dynamic symbols remain)\n");
    return o.str();
}

static string resolveAddr(const string& path, int kind, uint64_t v) {
    Elf x; if (!x.load(path)) return "ERROR: " + x.err;
    uint64_t base = x.base(), off = 0, va = 0;
    if (kind == 0) {
        off = v;
        if (!x.off2va(off, va)) return fmt("INVALID: file offset 0x%llx is outside every PT_LOAD file range (file size 0x%llx)\n", U(v), U(x.d.size()));
    } else {
        va = (kind == 1) ? v + base : v;
        if (!x.va2off(va, off)) {
            for (auto& p : x.ph) if (p.p_type == PT_LOAD && va >= p.p_vaddr + p.p_filesz && va < p.p_vaddr + p.p_memsz)
                return fmt("INVALID: VA 0x%llx is zero-fill (.bss): exists at runtime, no file bytes\n", U(va));
            return fmt("INVALID: 0x%llx is not covered by any PT_LOAD segment\n", U(va));
        }
    }
    int si = -1; char fl[4] = "---";
    for (size_t i = 0; i < x.ph.size(); i++) { auto& p = x.ph[i];
        if (p.p_type == PT_LOAD && off >= p.p_offset && off < p.p_offset + p.p_filesz) { si = (int)i;
            fl[0] = (p.p_flags & PF_R) ? 'R' : '-'; fl[1] = (p.p_flags & PF_W) ? 'W' : '-'; fl[2] = (p.p_flags & PF_X) ? 'X' : '-'; break; } }
    return fmt("OK\ninput kind   : %s\nfile offset  : 0x%llx\nRVA          : 0x%llx\nvirtual addr : 0x%llx\nimage base   : 0x%llx\nsegment      : PH[%d] %s\nruntime addr : <module base from maps> + 0x%llx\n",
               kind == 0 ? "file offset" : kind == 1 ? "RVA" : "virtual address", U(off), U(va - base), U(va), U(base), si, fl, U(va - base));
}

static string disasm(const uint8_t* code, size_t n, uint64_t addr, int maxIns) {
    csh h; if (cs_open(CS_ARCH_ARM64, CS_MODE_LITTLE_ENDIAN, &h) != CS_ERR_OK) return "ERROR: cs_open failed";
    cs_insn* ins = nullptr; size_t c = cs_disasm(h, code, n, addr, maxIns, &ins);
    if (!c) { cs_close(&h); return "ERROR: no valid ARM64 instructions at this address (data or unaligned?)"; }
    std::ostringstream o;
    for (size_t i = 0; i < c; i++) {
        o << fmt("%012llx  ", U(ins[i].address));
        for (int b = 0; b < ins[i].size; b++) o << fmt("%02x ", ins[i].bytes[b]);
        o << fmt(" %s %s\n", ins[i].mnemonic, ins[i].op_str);
    }
    cs_free(ins, c); cs_close(&h); return o.str();
}

static jstring js(JNIEnv* e, const string& s) {
    string t = s; for (auto& c : t) if ((unsigned char)c >= 0x80) c = '?';
    return e->NewStringUTF(t.c_str());
}
static string jstr(JNIEnv* e, jstring s) {
    const char* c = e->GetStringUTFChars(s, nullptr); string r = c ? c : ""; if (c) e->ReleaseStringUTFChars(s, c); return r;
}

/* ---- built-in demo target inside our own process ---- */
alignas(16) static uint8_t g_test[128];
static std::atomic<bool> g_started{false};
static void testLoop() {
    volatile uint8_t* p = g_test; unsigned t = 0;
    while (true) {
        std::this_thread::sleep_for(std::chrono::milliseconds(400)); t++;
        p[16] = (uint8_t)t; p[17] = (uint8_t)(t >> 8);
        if (t % 5 == 0) p[24] ^= 0xFF;
        if (t % 9 == 0) for (int i = 40; i < 44; i++) p[i] = (uint8_t)(t * 7 + i);
    }
}
extern "C" __attribute__((noinline)) int lmi_probe(int a, int b) { return a * 31 + b; }

extern "C" {
JNIEXPORT jstring JNICALL Java_com_lmi_inspector_Native_nElf(JNIEnv* e, jobject, jstring p) { return js(e, elfReport(jstr(e, p))); }
JNIEXPORT jstring JNICALL Java_com_lmi_inspector_Native_nResolve(JNIEnv* e, jobject, jstring p, jint k, jlong v) { return js(e, resolveAddr(jstr(e, p), k, (uint64_t)v)); }

JNIEXPORT jbyteArray JNICALL Java_com_lmi_inspector_Native_nRead(JNIEnv* e, jobject, jint pid, jlong addr, jint len) {
    if (len <= 0 || len > 65536) return nullptr;
    char p[64]; if (pid <= 0) snprintf(p, sizeof p, "/proc/self/mem"); else snprintf(p, sizeof p, "/proc/%d/mem", pid);
    int fd = open(p, O_RDONLY | O_CLOEXEC); if (fd < 0) return nullptr;
    vector<uint8_t> b(len); ssize_t r = pread64(fd, b.data(), len, (off64_t)addr); close(fd);
    if (r <= 0) return nullptr;
    jbyteArray a = e->NewByteArray((jsize)r); e->SetByteArrayRegion(a, 0, (jsize)r, (const jbyte*)b.data()); return a;
}
JNIEXPORT jstring JNICALL Java_com_lmi_inspector_Native_nDisasm(JNIEnv* e, jobject, jbyteArray code, jlong addr, jint max) {
    jsize n = e->GetArrayLength(code); vector<uint8_t> b(n); e->GetByteArrayRegion(code, 0, n, (jbyte*)b.data());
    return js(e, disasm(b.data(), n, (uint64_t)addr, max));
}
JNIEXPORT jstring JNICALL Java_com_lmi_inspector_Native_nDisasmFile(JNIEnv* e, jobject, jstring p, jlong off, jint count) {
    Elf x; if (!x.load(jstr(e, p))) return js(e, "ERROR: " + x.err);
    if (x.eh.e_machine != 183) return js(e, "ERROR: file is not AArch64");
    uint64_t o = (uint64_t)off, va = 0; if (o >= x.d.size()) return js(e, "ERROR: offset beyond end of file");
    string head;
    if (!x.off2va(o, va)) { va = o; head = "WARNING: offset not in PT_LOAD, showing file offset as address\n"; }
    size_t n = std::min<size_t>((size_t)count * 4, x.d.size() - o);
    return js(e, head + disasm(&x.d[o], n, va, count));
}
JNIEXPORT jlong JNICALL Java_com_lmi_inspector_Native_nTestAddr(JNIEnv*, jobject) {
    if (!g_started.exchange(true)) {
        memcpy(g_test, "LMI-TEST-BUFFER", 15);
        static const uint8_t code[] = {0x1F,0x20,0x03,0xD5, 0x00,0x00,0x80,0xD2, 0x00,0x04,0x00,0x91, 0xC0,0x03,0x5F,0xD6};
        memcpy(g_test + 64, code, sizeof code);
        std::thread(testLoop).detach();
    }
    return (jlong)(uintptr_t)g_test;
}
JNIEXPORT jlong JNICALL Java_com_lmi_inspector_Native_nCodeAddr(JNIEnv*, jobject) { return (jlong)(uintptr_t)&lmi_probe; }
}
