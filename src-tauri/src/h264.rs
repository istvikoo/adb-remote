//! Переписування H.264 SPS: прибирає буферизацію кадрів у декодері.
//!
//! Енкодери багатьох ТВ не вказують у SPS `max_num_reorder_frames`. Тоді
//! декодер (зокрема WebKit/VideoToolbox) мусить вважати, що кадри можуть
//! переставлятися, і тримає до 16 кадрів перед показом: картинка запізнюється
//! на півсекунди й більше, а останні зміни не з'являються, доки не прийдуть
//! нові кадри. Потік scrcpy без B-кадрів, тож дописуємо в SPS
//! `bitstream_restriction` з нульовим переставлянням.

use crate::adb::Result;

// ---------- біти ----------

struct BitReader<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> BitReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        BitReader { data, pos: 0 }
    }

    fn bit(&mut self) -> Result<u32> {
        let byte = *self.data.get(self.pos / 8).ok_or("SPS ended early")?;
        let b = (byte >> (7 - self.pos % 8)) & 1;
        self.pos += 1;
        Ok(b as u32)
    }

    fn bits(&mut self, n: u32) -> Result<u32> {
        let mut v = 0;
        for _ in 0..n {
            v = (v << 1) | self.bit()?;
        }
        Ok(v)
    }

    fn ue(&mut self) -> Result<u32> {
        let mut zeros = 0;
        while self.bit()? == 0 {
            zeros += 1;
            if zeros > 31 {
                return Err("Invalid Exp-Golomb code in SPS".into());
            }
        }
        Ok(((1u64 << zeros) - 1 + self.bits(zeros)? as u64) as u32)
    }

    fn se(&mut self) -> Result<i32> {
        let k = self.ue()? as i64;
        Ok(if k % 2 == 1 { (k + 1) / 2 } else { -(k / 2) } as i32)
    }
}

#[derive(Default)]
struct BitWriter {
    out: Vec<u8>,
    len: usize,
}

impl BitWriter {
    fn bit(&mut self, b: u32) {
        if self.len % 8 == 0 {
            self.out.push(0);
        }
        if b != 0 {
            *self.out.last_mut().unwrap() |= 1 << (7 - self.len % 8);
        }
        self.len += 1;
    }

    fn bits(&mut self, v: u32, n: u32) {
        for i in (0..n).rev() {
            self.bit((v >> i) & 1);
        }
    }

    fn ue(&mut self, v: u32) {
        let x = v as u64 + 1;
        let n = 64 - x.leading_zeros();
        self.bits(0, n - 1);
        for i in (0..n).rev() {
            self.bit(((x >> i) & 1) as u32);
        }
    }

    /// Копіює біти `[from, to)` з читача.
    fn copy(&mut self, src: &[u8], from: usize, to: usize) {
        for p in from..to {
            self.bit(((src[p / 8] >> (7 - p % 8)) & 1) as u32);
        }
    }

    fn trailing(mut self) -> Vec<u8> {
        self.bit(1);
        while self.len % 8 != 0 {
            self.bit(0);
        }
        self.out
    }
}

// ---------- EBSP ↔ RBSP ----------

fn unescape(ebsp: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(ebsp.len());
    let mut zeros = 0;
    for &b in ebsp {
        if zeros >= 2 && b == 3 {
            zeros = 0;
            continue;
        }
        zeros = if b == 0 { zeros + 1 } else { 0 };
        out.push(b);
    }
    out
}

fn escape(rbsp: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(rbsp.len() + 4);
    let mut zeros = 0;
    for &b in rbsp {
        if zeros >= 2 && b <= 3 {
            out.push(3);
            zeros = 0;
        }
        zeros = if b == 0 { zeros + 1 } else { 0 };
        out.push(b);
    }
    out
}

// ---------- SPS ----------

fn skip_scaling_list(r: &mut BitReader, size: u32) -> Result<()> {
    let (mut last, mut next) = (8i32, 8i32);
    for _ in 0..size {
        if next != 0 {
            next = (last + r.se()? + 256) % 256;
        }
        if next != 0 {
            last = next;
        }
    }
    Ok(())
}

fn skip_hrd(r: &mut BitReader) -> Result<()> {
    let cpb_cnt = r.ue()? + 1;
    if cpb_cnt > 32 {
        return Err("Invalid HRD in SPS".into());
    }
    r.bits(8)?; // bit_rate_scale, cpb_size_scale
    for _ in 0..cpb_cnt {
        r.ue()?;
        r.ue()?;
        r.bit()?;
    }
    r.bits(20)?; // чотири поля по 5 біт
    Ok(())
}

/// Переписує RBSP SPS (без байта заголовка NAL), ставлячи
/// `max_num_reorder_frames = 0`. Решта полів лишається як була.
fn rewrite_sps_rbsp(sps: &[u8]) -> Result<Vec<u8>> {
    let mut r = BitReader::new(sps);
    let profile = r.bits(8)?;
    r.bits(16)?; // constraint flags, level
    r.ue()?; // seq_parameter_set_id
    if matches!(profile, 100 | 110 | 122 | 244 | 44 | 83 | 86 | 118 | 128 | 138 | 139 | 134 | 135) {
        let chroma = r.ue()?;
        if chroma == 3 {
            r.bit()?;
        }
        r.ue()?;
        r.ue()?;
        r.bit()?;
        if r.bit()? == 1 {
            for i in 0..if chroma == 3 { 12 } else { 8 } {
                if r.bit()? == 1 {
                    skip_scaling_list(&mut r, if i < 6 { 16 } else { 64 })?;
                }
            }
        }
    }
    r.ue()?; // log2_max_frame_num_minus4
    match r.ue()? {
        0 => {
            r.ue()?;
        }
        1 => {
            r.bit()?;
            r.se()?;
            r.se()?;
            let n = r.ue()?;
            if n > 255 {
                return Err("Invalid SPS".into());
            }
            for _ in 0..n {
                r.se()?;
            }
        }
        _ => {}
    }
    let max_refs = r.ue()?;
    r.bit()?;
    r.ue()?;
    r.ue()?;
    if r.bit()? == 0 {
        r.bit()?;
    }
    r.bit()?;
    if r.bit()? == 1 {
        for _ in 0..4 {
            r.ue()?;
        }
    }

    let mut w = BitWriter::default();
    w.copy(sps, 0, r.pos);
    let dec_buffering = max_refs.max(1);

    if r.bit()? == 0 {
        // VUI немає: мінімальний VUI лише з bitstream_restriction.
        w.bit(1);
        w.bits(0, 8); // aspect, overscan, video_signal, chroma_loc, timing, nal_hrd, vcl_hrd, pic_struct
        w.bit(1);
        w.bit(1); // motion_vectors_over_pic_boundaries
        w.ue(2); // max_bytes_per_pic_denom (типове)
        w.ue(1); // max_bits_per_mb_denom (типове)
        w.ue(16);
        w.ue(16);
        w.ue(0); // max_num_reorder_frames
        w.ue(dec_buffering);
        return Ok(w.trailing());
    }

    // VUI є: копіюємо його до bitstream_restriction_flag.
    let vui_start = r.pos - 1;
    if r.bit()? == 1 && r.bits(8)? == 255 {
        r.bits(32)?;
    }
    if r.bit()? == 1 {
        r.bit()?;
    }
    if r.bit()? == 1 {
        r.bits(4)?;
        if r.bit()? == 1 {
            r.bits(24)?;
        }
    }
    if r.bit()? == 1 {
        r.ue()?;
        r.ue()?;
    }
    if r.bit()? == 1 {
        r.bits(32)?;
        r.bits(32)?;
        r.bit()?;
    }
    let nal_hrd = r.bit()?;
    if nal_hrd == 1 {
        skip_hrd(&mut r)?;
    }
    let vcl_hrd = r.bit()?;
    if vcl_hrd == 1 {
        skip_hrd(&mut r)?;
    }
    if nal_hrd == 1 || vcl_hrd == 1 {
        r.bit()?;
    }
    r.bit()?; // pic_struct_present_flag
    w.copy(sps, vui_start, r.pos);

    let (mut mv, mut bytes, mut bits, mut h, mut v) = (1, 2, 1, 16, 16);
    let mut buffering = dec_buffering;
    if r.bit()? == 1 {
        mv = r.bit()?;
        bytes = r.ue()?;
        bits = r.ue()?;
        h = r.ue()?;
        v = r.ue()?;
        r.ue()?; // старий max_num_reorder_frames
        buffering = r.ue()?.max(1);
    }
    w.bit(1);
    w.bit(mv);
    w.ue(bytes);
    w.ue(bits);
    w.ue(h);
    w.ue(v);
    w.ue(0);
    w.ue(buffering);
    Ok(w.trailing())
}

/// Знаходить SPS у потоці Annex B і переписує їх. Якщо SPS не вдалося
/// розібрати, лишає його як є (краще із затримкою, ніж без картинки).
pub fn patch_annexb(data: &[u8]) -> Vec<u8> {
    let starts = start_codes(data);
    if !starts.iter().any(|&(_, nal)| data.get(nal).is_some_and(|b| b & 0x1f == 7)) {
        return data.to_vec();
    }
    let mut out = Vec::with_capacity(data.len() + 16);
    out.extend_from_slice(&data[..starts.first().map_or(data.len(), |s| s.0)]);
    for (i, &(sc, nal)) in starts.iter().enumerate() {
        let end = starts.get(i + 1).map_or(data.len(), |s| s.0);
        let unit = &data[nal..end];
        out.extend_from_slice(&data[sc..nal]);
        match unit.first() {
            Some(&h) if h & 0x1f == 7 => match rewrite_sps_rbsp(&unescape(&unit[1..])) {
                Ok(rbsp) => {
                    out.push(h);
                    out.extend_from_slice(&escape(&rbsp));
                }
                Err(_) => out.extend_from_slice(unit),
            },
            _ => out.extend_from_slice(unit),
        }
    }
    out
}

/// Пари (початок стартового коду, початок NAL).
fn start_codes(data: &[u8]) -> Vec<(usize, usize)> {
    let mut v = Vec::new();
    let mut i = 0;
    while i + 3 <= data.len() {
        if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
            let sc = if i > 0 && data[i - 1] == 0 { i - 1 } else { i };
            v.push((sc, i + 3));
            i += 3;
        } else {
            i += 1;
        }
    }
    v
}

#[cfg(test)]
mod tests {
    use super::*;

    // SPS справжнього MiTV (Baseline, 960x540, без VUI).
    const TV_SPS: &[u8] = &[0x67, 0x42, 0x00, 0x28, 0xf4, 0x07, 0x80, 0x87, 0x48, 0x40, 0x40, 0x40, 0x80];

    #[test]
    fn exp_golomb_round_trip() {
        let mut w = BitWriter::default();
        for v in [0, 1, 2, 3, 7, 16, 255, 1000, 65535] {
            w.ue(v);
        }
        let data = w.trailing();
        let mut r = BitReader::new(&data);
        for v in [0, 1, 2, 3, 7, 16, 255, 1000, 65535] {
            assert_eq!(r.ue().unwrap(), v);
        }
    }

    #[test]
    fn escapes_round_trip() {
        let raw = [0, 0, 0, 0, 0, 1, 0, 0, 2, 0, 0, 3, 5];
        let esc = escape(&raw);
        assert_eq!(esc, [0, 0, 3, 0, 0, 3, 0, 1, 0, 0, 3, 2, 0, 0, 3, 3, 5]);
        assert_eq!(unescape(&esc), raw);
    }

    #[test]
    fn adds_vui_to_tv_sps() {
        let rbsp = unescape(&TV_SPS[1..]);
        let out = rewrite_sps_rbsp(&rbsp).unwrap();
        assert_ne!(out, rbsp);
        // Повторне переписування стабільне (VUI вже є, reorder уже 0).
        assert_eq!(rewrite_sps_rbsp(&out).unwrap(), out);
    }

    #[test]
    fn patches_config_packet() {
        let mut config = vec![0, 0, 0, 1];
        config.extend_from_slice(TV_SPS);
        let pps = [0, 0, 0, 1, 0x68, 0xee, 0x38, 0x80];
        config.extend_from_slice(&pps);
        let out = patch_annexb(&config);
        assert!(out.starts_with(&[0, 0, 0, 1, 0x67, 0x42, 0x00, 0x28]));
        assert!(out.ends_with(&pps));
        assert!(out.len() > config.len());
        // Пакет без SPS не змінюється.
        assert_eq!(patch_annexb(&pps), pps);
        // Зіпсований SPS лишається як є.
        let broken = [0, 0, 0, 1, 0x67, 0x64];
        assert_eq!(patch_annexb(&broken), broken);
    }
}
