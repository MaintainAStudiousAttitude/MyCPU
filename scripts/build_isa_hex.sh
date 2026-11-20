#!/usr/bin/env bash
# 把 riscv-tests 的 ELF 转成 harness 可用的 hex, 并导出 tohost 地址.
# 用法: scripts/build_isa_hex.sh [isa_dir] [out_dir] [prefix]
#   isa_dir 默认 /home/nalchr/riscv/target/share/riscv-tests/isa
#   out_dir 默认 <repo>/sim-out/isa-hex
#   prefix  默认 rv64ui-p-
# 输出: <out_dir>/<name>.hex (每行一个 64-bit 小端字), <out_dir>/<name>.tohost (十六进制地址)
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
ISA_DIR="${1:-/home/nalchr/riscv/target/share/riscv-tests/isa}"
OUT_DIR="${2:-$REPO/sim-out/isa-hex}"
PREFIX="${3:-rv64ui-p-}"
TOOLS="${RISCV_TOOLS:-/home/nalchr/riscv/tools/bin}"
OBJCOPY="$TOOLS/riscv64-unknown-elf-objcopy"
NM="$TOOLS/riscv64-unknown-elf-nm"

mkdir -p "$OUT_DIR"
tmp="$(mktemp)"
trap 'rm -f "$tmp"' EXIT

count=0
for elf in "$ISA_DIR"/"$PREFIX"*; do
  case "$elf" in *.dump) continue ;; esac
  name="$(basename "$elf")"

  "$OBJCOPY" -O binary "$elf" "$tmp"
  python3 -I - "$tmp" > "$OUT_DIR/$name.hex" <<'EOF'
import sys
with open(sys.argv[1], "rb") as f:
    while b := f.read(8):
        print(f"{int.from_bytes(b.ljust(8, bytes(1)), 'little'):016x}")
EOF
  "$NM" "$elf" | awk '$3=="tohost"{print $1}' > "$OUT_DIR/$name.tohost"

  if [ ! -s "$OUT_DIR/$name.tohost" ]; then
    echo "ERROR: $name has no tohost symbol" >&2
    exit 1
  fi
  count=$((count + 1))
done
echo "converted $count tests into $OUT_DIR"
