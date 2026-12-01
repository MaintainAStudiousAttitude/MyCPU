package MyCPU

import chisel3._
import circt.stage.ChiselStage
import MyCPU.common._

object Elaborate extends App {
    // 可选参数: 输出目录 (默认当前目录，行为与之前一致)
    val outDir = if (args.nonEmpty) args(0) else "."
    java.nio.file.Files.createDirectories(java.nio.file.Paths.get(outDir))

    println("🚀 正在将 Baby R10k 编译为 SystemVerilog...")
    implicit val p = CoreParams(
    xLen = 64,
    numLRegs = 32,
    numPRegs = 64,
    numRobEntries = 16,
    numIssueEntries = 8,
    fetchWidth = 2,
    decodeWidth = 2
  )
  implicit val tlp: TileLinkParams = TileLinkParams()
  ChiselStage.emitSystemVerilogFile(
    new MyCoreTop,
    args = Array("--target-dir", outDir),  // 按模块拆分的 .sv 与 filelist.f 都写到这里
    firtoolOpts = Array(
      "-disable-all-randomization", // 去掉 Chisel 自动生成的随机初始化噪声代码
      "-strip-debug-info"           // 去掉多余的调试信息，让代码更干净
    )
  )

  println(s"✅ 编译完成！请查看 $outDir/ 下的 .sv 与 filelist.f")

}
