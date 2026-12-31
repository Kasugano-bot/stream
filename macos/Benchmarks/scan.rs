#[inline(never)]
fn scan(b: &[u8], mut value: u64) -> u64 {
    let mut p = 13usize;
    while p + 15 <= b.len() {
        let n = (b[p+1] as usize) << 16 | (b[p+2] as usize) << 8 | b[p+3] as usize;
        if n == 0 || p + 15 + n > b.len() { break; }
        let t = (b[p+7] as u64) << 24 | (b[p+4] as u64) << 16 | (b[p+5] as u64) << 8 | b[p+6] as u64;
        let key = b[p] == 9 && (b[p+11] >> 4) == 1;
        value = value.wrapping_mul(31).wrapping_add(t).wrapping_add(n as u64).wrapping_add(key as u64);
        p += n + 15;
    }
    value
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let b = std::fs::read(&args[1]).unwrap();
    let n: usize = args[2].parse().unwrap();
    let mut result = 0u64;
    let start = std::time::Instant::now();
    for _ in 0..n { result = scan(&b,result); }
    println!("{} {}", result, start.elapsed().as_nanos());
}
