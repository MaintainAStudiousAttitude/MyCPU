#!/bin/bash
# 快速验证 Rocket-chip 是否可以在当前环境下编译
# 作者：Claude
# 日期：2026-11-22

set -e

echo "=========================================="
echo "阶段 2.0: Rocket-chip 兼容性验证"
echo "=========================================="
echo ""

# 1. 创建测试分支
echo "[1/5] 创建测试分支..."
git checkout -b test/rocket-chip-compat 2>/dev/null || git checkout test/rocket-chip-compat

# 2. 备份原始 build.mill
echo "[2/5] 备份 build.mill..."
cp build.mill build.mill.backup

# 3. 修改 build.mill 添加 rocket-chip 依赖
echo "[3/5] 添加 rocket-chip 依赖..."
cat > build.mill << 'EOF'
//| mill-version: 1.1.2
package build

import mill._
import mill.scalalib._

object `MyCPU` extends SbtModule {
  def scalaVersion = "2.13.18"
  def chiselVersion = "7.16.0"

  def moduleDir = super.moduleDir / os.up

  override def scalacOptions = Seq(
    "-language:reflectiveCalls",
    "-deprecation",
    "-feature",
    "-Xcheckinit",
    "-Ymacro-annotations",
  )
  override def mvnDeps = Seq(
    mvn"org.chipsalliance::chisel:$chiselVersion",
    // [TEST] 添加 rocket-chip
    mvn"edu.berkeley.cs::rocket-chip:1.6.0",
  )
  override def scalacPluginMvnDeps = Seq(
    mvn"org.chipsalliance:::chisel-plugin:$chiselVersion",
  )
  object test extends SbtTests with TestModule.ScalaTest {
    override def mvnDeps = Seq(
      mvn"org.scalatest::scalatest::3.2.20",
    )
  }
}
EOF

# 4. 尝试编译
echo "[4/5] 尝试编译（下载依赖可能需要几分钟）..."
if ./mill MyCPU.compile 2>&1 | tee /tmp/rocket-chip-test.log; then
    echo ""
    echo "=========================================="
    echo "✅ 成功！Rocket-chip 1.6.0 可以编译"
    echo "=========================================="
    echo ""
    echo "下一步："
    echo "1. 合并这个改动到 main"
    echo "2. 进入阶段 2.1a（使用 Rocket-chip）"
    RESULT=0
else
    echo ""
    echo "=========================================="
    echo "❌ 失败：版本冲突"
    echo "=========================================="
    echo ""
    echo "错误详情见: /tmp/rocket-chip-test.log"
    echo ""
    echo "下一步："
    echo "1. 尝试其他版本（1.5.x, 1.7.x）"
    echo "2. 或进入阶段 2.1b（自实现 TileLink）"
    RESULT=1
fi

# 5. 恢复原始 build.mill
echo "[5/5] 恢复原始配置..."
mv build.mill.backup build.mill

exit $RESULT
