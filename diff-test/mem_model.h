// 共享内存模型：按 64 位字存储，所有 hart 共用一份。
#pragma once
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <vector>

class MemModel {
public:
  static constexpr uint64_t BASE = 0x80000000ull;

  explicit MemModel(uint64_t size_bytes = 1 << 20) : words_(size_bytes / 8, 0) {}

  bool load_bin(const char* path) {
    FILE* f = fopen(path, "rb");
    if (!f) return false;
    size_t n = fread(words_.data(), 1, words_.size() * 8, f);
    fclose(f);
    return n > 0;
  }

  bool in_range(uint64_t addr) const {
    return addr >= BASE && (addr - BASE) / 8 < words_.size();
  }

  // 越界读返回 0，调用方应自行告警
  uint64_t read64(uint64_t addr) const {
    return in_range(addr) ? words_[(addr - BASE) / 8] : 0;
  }

  void write(uint64_t addr, uint64_t data, uint8_t byte_mask) {
    if (!in_range(addr)) return;
    uint64_t m = 0;
    for (int i = 0; i < 8; i++)
      if (byte_mask & (1u << i)) m |= 0xffull << (8 * i);
    uint64_t& w = words_[(addr - BASE) / 8];
    w = (data & m) | (w & ~m);
  }

private:
  std::vector<uint64_t> words_;
};
