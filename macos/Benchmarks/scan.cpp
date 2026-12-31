#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <vector>

[[gnu::noinline]] static uint64_t scan(const std::vector<uint8_t> &b, uint64_t value) {
    for (size_t p = 13; p + 15 <= b.size();) {
        const size_t n = b[p+1] << 16 | b[p+2] << 8 | b[p+3];
        if (n == 0 || p + 15 + n > b.size()) break;
        const uint64_t t = uint64_t(b[p+7]) << 24 | b[p+4] << 16 | b[p+5] << 8 | b[p+6];
        const bool key = b[p] == 9 && b[p+11] >> 4 == 1;
        value = value * 31 + t + n + key;
        p += n + 15;
    }
    return value;
}
int main(int argc, char **argv) {
    auto file = fopen(argv[1], "rb");
    if (!file) return 1;
    fseek(file,0,SEEK_END);
    std::vector<uint8_t> bytes(ftell(file));
    rewind(file);
    if (fread(bytes.data(),1,bytes.size(),file) != bytes.size()) return 1;
    fclose(file);
    uint64_t result = 0;
    const int reps = atoi(argv[2]);
    auto start = std::chrono::steady_clock::now();
    for (int i=0;i<reps;i++) result = scan(bytes,result);
    auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now()-start).count();
    printf("%llu %lld\n", result, (long long)ns);
}
