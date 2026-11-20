error id: file://<WORKSPACE>/src/main/scala/CPU/Elaborate.scala:emitSystemVerilogFile.
file://<WORKSPACE>/src/main/scala/CPU/Elaborate.scala
empty definition using pc, found symbol in pc: 
empty definition using semanticdb
empty definition using fallback
non-local guesses:
	 -chisel3/ChiselStage.emitSystemVerilogFile.
	 -chisel3/ChiselStage.emitSystemVerilogFile#
	 -chisel3/ChiselStage.emitSystemVerilogFile().
	 -circt/stage/ChiselStage.emitSystemVerilogFile.
	 -circt/stage/ChiselStage.emitSystemVerilogFile#
	 -circt/stage/ChiselStage.emitSystemVerilogFile().
	 -MyCPU.common.ChiselStage.emitSystemVerilogFile.
	 -MyCPU.common.ChiselStage.emitSystemVerilogFile#
	 -MyCPU.common.ChiselStage.emitSystemVerilogFile().
	 -ChiselStage.emitSystemVerilogFile.
	 -ChiselStage.emitSystemVerilogFile#
	 -ChiselStage.emitSystemVerilogFile().
	 -scala/Predef.ChiselStage.emitSystemVerilogFile.
	 -scala/Predef.ChiselStage.emitSystemVerilogFile#
	 -scala/Predef.ChiselStage.emitSystemVerilogFile().
offset: 364
uri: file://<WORKSPACE>/src/main/scala/CPU/Elaborate.scala
text:
```scala
package MyCPU

import chisel3._
import circt.stage.ChiselStage
import MyCPU.common._

object Elaborate extends App {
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
  ChiselStage.e@@mitSystemVerilogFile(
    new MyCoreTop,
    firtoolOpts = Array(
      "-disable-all-randomization", // 去掉 Chisel 自动生成的随机初始化噪声代码
      "-strip-debug-info",          // 去掉多余的调试信息，让代码更干净
      "-o", "BabyR10k_Core.sv"      // 指定输出文件名
    )
  )

  println("✅ 编译完成！请在项目根目录下查看 BabyR10k_Core.sv")

}

```


#### Short summary: 

empty definition using pc, found symbol in pc: 