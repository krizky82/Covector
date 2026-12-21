//! Bounds-checked ELF64 parser and symbol lookup used by the native framework hook.
//!
//! The C++ side still owns base-address discovery, file mapping and `.gnu_debugdata`
//! decompression. Everything that walks section headers, symbol tables and hash tables lives here:
//! a malformed or poisoned image can only make a lookup return zero, never read past the buffer.

use std::ffi::{c_char, c_void};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr;
use std::sync::OnceLock;

const SHT_PROGBITS: u32 = 1;
const SHT_SYMTAB: u32 = 2;
const SHT_STRTAB: u32 = 3;
const SHT_HASH: u32 = 5;
const SHT_NOBITS: u32 = 8;
const SHT_DYNSYM: u32 = 11;
const SHT_GNU_HASH: u32 = 0x6fff_fff6;
const SHF_ALLOC: u64 = 0x2;
const STT_OBJECT: u8 = 1;
const STT_FUNC: u8 = 2;
const SHDR_SIZE: usize = 64;
const SYM_SIZE: usize = 24;

#[derive(Clone, Copy)]
struct RawImage {
    ptr: *const u8,
    len: usize,
}

impl RawImage {
    unsafe fn bytes(self) -> &'static [u8] { unsafe {
        if self.ptr.is_null() {
            &[]
        } else {
            std::slice::from_raw_parts(self.ptr, self.len)
        }
    }}
}

#[derive(Clone, Copy)]
struct Section {
    name_off: u32,
    kind: u32,
    flags: u64,
    addr: u64,
    offset: u64,
    size: u64,
    entsize: u64,
}

#[derive(Clone)]
struct Sym {
    name: Box<[u8]>,
    value: u64,
}

struct SysvHash {
    buckets: Vec<u32>,
    chains: Vec<u32>,
}

struct GnuHash {
    bloom: Vec<u64>,
    buckets: Vec<u32>,
    chains: Vec<u32>,
    symndx: u32,
    shift2: u32,
}

struct ParsedElf {
    bias: u64,
    dynsyms: Vec<Sym>,
    sysv: Option<SysvHash>,
    gnu: Option<GnuHash>,
    // `.symtab` is parsed on the first linear lookup: most resolutions stop at a hash table.
    symtab_image: Option<RawImage>,
    symtab_offset: usize,
    symtab_count: usize,
    symtab_str_offset: usize,
    symtab_str_size: usize,
    linear: OnceLock<Vec<Sym>>,
}

// C++ shares one parsed image across the threads that install and invoke hooks. The image itself is
// read-only mmap/debugdata memory, and the only lazily built state is inside a OnceLock.
unsafe impl Sync for ParsedElf {}

fn u16_at(bytes: &[u8], off: usize) -> Option<u16> {
    Some(u16::from_le_bytes(bytes.get(off..off + 2)?.try_into().ok()?))
}

fn u32_at(bytes: &[u8], off: usize) -> Option<u32> {
    Some(u32::from_le_bytes(bytes.get(off..off + 4)?.try_into().ok()?))
}

fn u64_at(bytes: &[u8], off: usize) -> Option<u64> {
    Some(u64::from_le_bytes(bytes.get(off..off + 8)?.try_into().ok()?))
}

fn slice_at(bytes: &[u8], off: usize, len: usize) -> Option<&[u8]> {
    let end = off.checked_add(len)?;
    bytes.get(off..end)
}

fn cstr_at(table: &[u8], off: usize) -> Option<&[u8]> {
    let rest = table.get(off..)?;
    let end = rest.iter().position(|b| *b == 0)?;
    Some(&rest[..end])
}

fn section_bytes(bytes: &[u8], section: Section) -> Option<&[u8]> {
    if section.kind == SHT_NOBITS {
        return None;
    }
    slice_at(bytes, section.offset as usize, section.size as usize)
}

fn parse_sections(bytes: &[u8]) -> Option<(Vec<Section>, &[u8])> {
    if bytes.len() < 64 || &bytes[..4] != b"\x7fELF" || bytes[4] != 2 || bytes[5] != 1 {
        return None;
    }
    let shoff = u64_at(bytes, 0x28)? as usize;
    if u16_at(bytes, 0x3a)? as usize != SHDR_SIZE {
        return None;
    }
    let shnum = u16_at(bytes, 0x3c)? as usize;
    let shstrndx = u16_at(bytes, 0x3e)? as usize;
    if shnum == 0 || shstrndx >= shnum {
        return None;
    }
    let table = slice_at(bytes, shoff, shnum.checked_mul(SHDR_SIZE)?)?;
    let sections = table
        .as_chunks::<SHDR_SIZE>().0.iter()
        .map(|sh| Section {
            name_off: u32_at(sh, 0).unwrap_or(0),
            kind: u32_at(sh, 4).unwrap_or(0),
            flags: u64_at(sh, 8).unwrap_or(0),
            addr: u64_at(sh, 16).unwrap_or(0),
            offset: u64_at(sh, 24).unwrap_or(0),
            size: u64_at(sh, 32).unwrap_or(0),
            entsize: u64_at(sh, 56).unwrap_or(0),
        })
        .collect::<Vec<_>>();
    let names = section_bytes(bytes, sections[shstrndx])?;
    for section in &sections {
        if section.kind != SHT_NOBITS && section_bytes(bytes, *section).is_none() {
            return None;
        }
    }
    Some((sections, names))
}

fn section_name<'a>(names: &'a [u8], section: &Section) -> Option<&'a [u8]> {
    cstr_at(names, section.name_off as usize)
}

fn parse_symbols(bytes: &[u8], section: Section, strings: &[u8]) -> Vec<Sym> {
    let Some(data) = section_bytes(bytes, section) else {
        return Vec::new();
    };
    data.as_chunks::<SYM_SIZE>().0.iter()
        .filter_map(|sym| {
            let name_off = u32_at(sym, 0)? as usize;
            let name = cstr_at(strings, name_off)?;
            Some(Sym {
                name: name.to_vec().into_boxed_slice(),
                value: u64_at(sym, 8)?,
            })
        })
        .collect()
}

fn parse_sysv(bytes: &[u8], section: Section) -> Option<SysvHash> {
    let data = section_bytes(bytes, section)?;
    let nbucket = u32_at(data, 0)? as usize;
    let nchain = u32_at(data, 4)? as usize;
    if nbucket == 0 {
        return None;
    }
    let buckets_len = nbucket.checked_mul(4)?;
    let chains_len = nchain.checked_mul(4)?;
    let total = 8usize.checked_add(buckets_len)?.checked_add(chains_len)?;
    let data = slice_at(data, 0, total)?;
    let buckets = (0..nbucket)
        .map(|i| u32_at(data, 8 + i * 4))
        .collect::<Option<Vec<_>>>()?;
    let chains = (0..nchain)
        .map(|i| u32_at(data, 8 + buckets_len + i * 4))
        .collect::<Option<Vec<_>>>()?;
    Some(SysvHash { buckets, chains })
}

fn parse_gnu(bytes: &[u8], section: Section, symbol_count: usize) -> Option<GnuHash> {
    let data = section_bytes(bytes, section)?;
    let nbucket = u32_at(data, 0)? as usize;
    let symndx = u32_at(data, 4)?;
    let bloom_size = u32_at(data, 8)? as usize;
    let shift2 = u32_at(data, 12)?;
    if bloom_size == 0 || nbucket == 0 {
        return None;
    }
    let bloom_len = bloom_size.checked_mul(8)?;
    let buckets_len = nbucket.checked_mul(4)?;
    let header = 16usize.checked_add(bloom_len)?.checked_add(buckets_len)?;
    let available = data.len().checked_sub(header)? / 4;
    if available < symbol_count.saturating_sub(symndx as usize) {
        return None;
    }
    let bloom = (0..bloom_size)
        .map(|i| u64_at(data, 16 + i * 8))
        .collect::<Option<Vec<_>>>()?;
    let buckets = (0..nbucket)
        .map(|i| u32_at(data, 16 + bloom_len + i * 4))
        .collect::<Option<Vec<_>>>()?;
    let chains = (0..available)
        .map(|i| u32_at(data, header + i * 4))
        .collect::<Option<Vec<_>>>()?;
    Some(GnuHash {
        bloom,
        buckets,
        chains,
        symndx,
        shift2,
    })
}

impl ParsedElf {
    fn parse(raw: RawImage) -> Option<Self> {
        let bytes = unsafe { raw.bytes() };
        let (sections, names) = parse_sections(bytes)?;

        let mut dynsym = None;
        let mut strings = None;
        let mut symtab = None;
        let mut symtab_strings = None;
        let mut bias = 0;
        let mut bias_set = false;
        let mut hash_sections = Vec::new();

        for section in &sections {
            if section_bytes(bytes, *section).is_none() {
                continue;
            }
            let name = section_name(names, section).unwrap_or(b"");
            if section.kind == SHT_DYNSYM && dynsym.is_none() {
                dynsym = Some(*section);
            }
            if section.kind == SHT_STRTAB && dynsym.is_some() && strings.is_none() {
                strings = slice_at(bytes, section.offset as usize, section.size as usize);
            }
            if section.kind == SHT_STRTAB && name == b".strtab" {
                symtab_strings = Some(*section);
            }
            if section.kind == SHT_SYMTAB && name == b".symtab" && section.entsize >= SYM_SIZE as u64 {
                symtab = Some(*section);
            }
            if section.kind == SHT_PROGBITS
                && dynsym.is_some()
                && strings.is_some()
                && !bias_set
                && section.flags & SHF_ALLOC != 0
                && section.addr > section.offset
            {
                bias = section.addr - section.offset;
                bias_set = true;
            }
            if matches!(section.kind, SHT_HASH | SHT_GNU_HASH) {
                hash_sections.push(*section);
            }
        }

        let symbol_count = dynsym
            .map(|s| s.size as usize / SYM_SIZE)
            .unwrap_or(0);
        let dynsyms = match (dynsym, strings) {
            (Some(section), Some(strings)) => parse_symbols(bytes, section, strings),
            _ => Vec::new(),
        };
        let mut sysv = None;
        let mut gnu = None;
        for section in hash_sections {
            if section.kind == SHT_HASH && sysv.is_none() {
                sysv = parse_sysv(bytes, section);
            } else if section.kind == SHT_GNU_HASH && gnu.is_none() {
                gnu = parse_gnu(bytes, section, symbol_count);
            }
        }

        let mut parsed = Self {
            bias,
            dynsyms,
            sysv,
            gnu,
            symtab_image: None,
            symtab_offset: 0,
            symtab_count: 0,
            symtab_str_offset: 0,
            symtab_str_size: 0,
            linear: OnceLock::new(),
        };
        if let (Some(symtab), Some(strings)) = (symtab, symtab_strings) {
            parsed.set_symtab(raw, symtab, strings);
        }
        Some(parsed)
    }

    fn set_symtab(&mut self, raw: RawImage, symtab: Section, strings: Section) {
        self.symtab_image = Some(raw);
        self.symtab_offset = symtab.offset as usize;
        self.symtab_count = symtab.size as usize / SYM_SIZE;
        self.symtab_str_offset = strings.offset as usize;
        self.symtab_str_size = strings.size as usize;
    }

    fn add_symtab(&mut self, raw: RawImage) -> bool {
        let bytes = unsafe { raw.bytes() };
        let Some((sections, names)) = parse_sections(bytes) else {
            return false;
        };
        let mut symtab = None;
        let mut strings = None;
        for section in &sections {
            if section_bytes(bytes, *section).is_none() {
                continue;
            }
            let name = section_name(names, section).unwrap_or(b"");
            if section.kind == SHT_SYMTAB && name == b".symtab" && section.entsize >= SYM_SIZE as u64 {
                symtab = Some(*section);
            }
            if section.kind == SHT_STRTAB && name == b".strtab" {
                strings = Some(*section);
            }
        }
        match (symtab, strings) {
            (Some(symtab), Some(strings)) => {
                self.set_symtab(raw, symtab, strings);
                true
            }
            _ => false,
        }
    }

    fn gnu_lookup(&self, name: &[u8], hash: u32) -> u64 {
        let Some(table) = &self.gnu else {
            return 0;
        };
        let bloom_bits = 64usize;
        let word = table.bloom[(hash as usize / bloom_bits) % table.bloom.len()];
        let first = 1u64 << (hash % bloom_bits as u32);
        let second = 1u64 << (hash.wrapping_shr(table.shift2) % bloom_bits as u32);
        if word & (first | second) != (first | second) {
            return 0;
        }
        let mut index = *table.buckets.get(hash as usize % table.buckets.len()).unwrap_or(&0) as usize;
        if index < table.symndx as usize {
            return 0;
        }
        #[allow(clippy::explicit_counter_loop)] // `index` starts at the bucket head, not 0
        for _ in 0..self.dynsyms.len() {
            let chain = match table.chains.get(index - table.symndx as usize) {
                Some(chain) => *chain,
                None => return 0,
            };
            let symbol = match self.dynsyms.get(index) {
                Some(symbol) => symbol,
                None => return 0,
            };
            if (chain ^ hash) >> 1 == 0 && symbol.name.as_ref() == name {
                return symbol.value;
            }
            if chain & 1 != 0 {
                return 0;
            }
            index += 1;
        }
        0
    }

    fn sysv_lookup(&self, name: &[u8], hash: u32) -> u64 {
        let Some(table) = &self.sysv else {
            return 0;
        };
        let mut index = match table.buckets.get(hash as usize % table.buckets.len()) {
            Some(index) => *index as usize,
            None => return 0,
        };
        for _ in 0..self.dynsyms.len() {
            if index == 0 {
                return 0;
            }
            let symbol = match self.dynsyms.get(index) {
                Some(symbol) => symbol,
                None => return 0,
            };
            if symbol.name.as_ref() == name {
                return symbol.value;
            }
            index = match table.chains.get(index) {
                Some(next) => *next as usize,
                None => return 0,
            };
        }
        0
    }

    fn linear(&self) -> &[Sym] {
        self.linear.get_or_init(|| {
            let Some(raw) = self.symtab_image else {
                return Vec::new();
            };
            let bytes = unsafe { raw.bytes() };
            let Some(strings) = slice_at(bytes, self.symtab_str_offset, self.symtab_str_size) else {
                return Vec::new();
            };
            let Some(table) = slice_at(bytes, self.symtab_offset, self.symtab_count.saturating_mul(SYM_SIZE))
            else {
                return Vec::new();
            };
            let mut symbols = Vec::new();
            for sym in table.as_chunks::<SYM_SIZE>().0 {
                let kind = sym[4] & 0xf;
                let size = match u64_at(sym, 16) {
                    Some(size) => size,
                    None => continue,
                };
                if kind != STT_FUNC && kind != STT_OBJECT {
                    continue;
                }
                if size == 0 {
                    continue;
                }
                let Some(name) = cstr_at(strings, u32_at(sym, 0).unwrap_or(0) as usize) else {
                    continue;
                };
                symbols.push(Sym {
                    name: name.to_vec().into_boxed_slice(),
                    value: u64_at(sym, 8).unwrap_or(0),
                });
            }
            symbols.sort_by(|a, b| a.name.cmp(&b.name));
            symbols
        })
    }

    fn linear_lower_bound(&self, key: &[u8]) -> usize {
        let symbols = self.linear();
        let mut low = 0;
        let mut high = symbols.len();
        while low < high {
            let mid = low + (high - low) / 2;
            if symbols[mid].name.as_ref() < key {
                low = mid + 1;
            } else {
                high = mid;
            }
        }
        low
    }

    fn symbol_offset(&self, name: &[u8]) -> u64 {
        if self.gnu.is_some() {
            let offset = self.gnu_lookup(name, gnu_hash(name));
            if offset != 0 {
                return offset;
            }
        }
        if self.sysv.is_some() {
            let offset = self.sysv_lookup(name, elf_hash(name));
            if offset != 0 {
                return offset;
            }
        }
        let symbols = self.linear();
        let index = self.linear_lower_bound(name);
        match symbols.get(index) {
            Some(symbol) if symbol.name.as_ref() == name => symbol.value,
            _ => 0,
        }
    }

    fn prefix_offset(&self, prefix: &[u8]) -> u64 {
        let symbols = self.linear();
        let index = self.linear_lower_bound(prefix);
        match symbols.get(index) {
            Some(symbol) if symbol.name.as_ref().starts_with(prefix) => symbol.value,
            _ => 0,
        }
    }
}

fn gnu_hash(name: &[u8]) -> u32 {
    let mut hash = 5381u32;
    for byte in name {
        hash = hash.wrapping_mul(33).wrapping_add(*byte as u32);
    }
    hash
}

fn elf_hash(name: &[u8]) -> u32 {
    let mut hash = 0u32;
    for byte in name {
        hash = (hash << 4).wrapping_add(*byte as u32);
        let high = hash & 0xf000_0000;
        if high != 0 {
            hash ^= high >> 24;
        }
        hash &= !high;
    }
    hash
}

fn guard<T, F: FnOnce() -> T>(fallback: T, body: F) -> T {
    catch_unwind(AssertUnwindSafe(body)).unwrap_or(fallback)
}

/// Parses an ELF64 image. The returned handle borrows `data`; the caller must free it before the
/// mapped image goes away. A null result means the image could not be parsed safely.
#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and a handle must come
/// from the matching open function and be used from one thread at a time.
pub unsafe extern "C" fn vxe_parse_image(data: *const c_void, len: usize) -> *mut c_void {
    guard(ptr::null_mut(), || {
        if data.is_null() {
            return ptr::null_mut();
        }
        let raw = RawImage {
            ptr: data as *const u8,
            len,
        };
        ParsedElf::parse(raw)
            .map(|parsed| Box::into_raw(Box::new(parsed)) as *mut c_void)
            .unwrap_or(ptr::null_mut())
    })
}

/// Merges the `.symtab` from a decompressed `.gnu_debugdata` image into an existing handle.
#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and a handle must come
/// from the matching open function and be used from one thread at a time.
pub unsafe extern "C" fn vxe_add_symtab(image: *mut c_void, data: *const c_void, len: usize) -> i32 { unsafe {
    guard(0, || {
        if image.is_null() || data.is_null() {
            return 0;
        }
        let parsed = &mut *(image as *mut ParsedElf);
        let raw = RawImage {
            ptr: data as *const u8,
            len,
        };
        i32::from(parsed.add_symtab(raw))
    })
}}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and a handle must come
/// from the matching open function and be used from one thread at a time.
pub unsafe extern "C" fn vxe_symbol_offset(
    image: *const c_void,
    name: *const c_char,
    name_len: usize,
) -> u64 { unsafe {
    guard(0, || {
        if image.is_null() || name.is_null() {
            return 0;
        }
        let parsed = &*(image as *const ParsedElf);
        parsed.symbol_offset(std::slice::from_raw_parts(name, name_len))
    })
}}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and a handle must come
/// from the matching open function and be used from one thread at a time.
pub unsafe extern "C" fn vxe_prefix_offset(
    image: *const c_void,
    prefix: *const c_char,
    prefix_len: usize,
) -> u64 { unsafe {
    guard(0, || {
        if image.is_null() || prefix.is_null() {
            return 0;
        }
        let parsed = &*(image as *const ParsedElf);
        parsed.prefix_offset(std::slice::from_raw_parts(prefix, prefix_len))
    })
}}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and a handle must come
/// from the matching open function and be used from one thread at a time.
pub unsafe extern "C" fn vxe_bias(image: *const c_void) -> u64 { unsafe {
    guard(0, || {
        if image.is_null() {
            return 0;
        }
        (&*(image as *const ParsedElf)).bias
    })
}}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and a handle must come
/// from the matching open function and be used from one thread at a time.
pub unsafe extern "C" fn vxe_free_image(image: *mut c_void) { unsafe {
    guard((), || {
        if !image.is_null() {
            drop(Box::from_raw(image as *mut ParsedElf));
        }
    })
}}
