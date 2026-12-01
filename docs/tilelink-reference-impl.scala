#!/usr/bin/env scala
// TileLink-UL 核心定义（如果需要自实现）
// 仅供参考，实际使用时在 Scala/Chisel 中实现

package MyCPU.common

import chisel3._
import chisel3.util._

// ============================================================================
// TileLink-UL 操作码定义
// ============================================================================
object TLOpcode {
  // Channel A (request)
  val PutFullData   = 0.U(3.W)
  val PutPartialData = 1.U(3.W)
  val Arithmetic     = 2.U(3.W)
  val Logical        = 3.U(3.W)
  val Get            = 4.U(3.W)
  val Intent         = 5.U(3.W)

  // Channel D (response)
  val AccessAck     = 0.U(3.W)
  val AccessAckData = 1.U(3.W)
  val HintAck       = 2.U(3.W)
}

// ============================================================================
// Channel A: Manager → Client（请求）
// ============================================================================
class TLChannelA(addrWidth: Int = 64, idWidth: Int = 4) extends Bundle {
  val opcode = UInt(3.W)         // 操作类型
  val param  = UInt(3.W)         // 操作参数（AMO 类型等）
  val size   = UInt(3.W)         // log2(字节数)：0=1B, 1=2B, 2=4B, 3=8B
  val source = UInt(idWidth.W)   // 请求 ID（用于乱序响应匹配）
  val address = UInt(addrWidth.W) // 物理地址
  val mask   = UInt(8.W)         // 字节掩码（8 字节数据的哪些字节有效）
  val data   = UInt(64.W)        // 写数据
  val corrupt = Bool()           // 数据是否损坏（可选，可固定为 0）
}

// ============================================================================
// Channel D: Client → Manager（响应）
// ============================================================================
class TLChannelD(dataWidth: Int = 64, idWidth: Int = 4) extends Bundle {
  val opcode = UInt(3.W)         // AccessAck、AccessAckData 等
  val param  = UInt(2.W)         // 响应参数
  val size   = UInt(3.W)         // 返回数据大小
  val source = UInt(idWidth.W)   // 对应请求的 source ID
  val sink   = UInt(1.W)         // 返回 ID（通常固定 0）
  val denied = Bool()            // 是否拒绝访问
  val data   = UInt(dataWidth.W) // 读数据
  val corrupt = Bool()           // 数据是否损坏
}

// ============================================================================
// Channel E: Manager → Client（确认）
// ============================================================================
class TLChannelE(idWidth: Int = 4) extends Bundle {
  val sink = UInt(1.W)           // 确认哪个 D 通道
}

// ============================================================================
// 完整的 TileLink-UL 接口
// ============================================================================
class TileLinkUL(addrWidth: Int = 64, idWidth: Int = 4) extends Bundle {
  // 请求通道
  val a = Decoupled(new TLChannelA(addrWidth, idWidth))

  // 响应通道（带背压）
  val d = Flipped(Decoupled(new TLChannelD(64, idWidth)))

  // 确认通道（可选，简化设计可不用）
  // val e = Decoupled(new TLChannelE(1))
}

// ============================================================================
// 便利函数：生成 Get 请求
// ============================================================================
object TLHelper {
  def mkGet(
    source: UInt,
    address: UInt,
    size: UInt  // log2(字节数)
  ): TLChannelA = {
    val req = Wire(new TLChannelA())
    req.opcode  := TLOpcode.Get
    req.param   := 0.U
    req.size    := size
    req.source  := source
    req.address := address
    req.mask    := ((1.U(8.W) << (1.U << size)) - 1.U) << (address(2, 0)) // 自动对齐掩码
    req.data    := 0.U
    req.corrupt := false.B
    req
  }

  def mkPut(
    source: UInt,
    address: UInt,
    size: UInt,
    data: UInt,
    mask: UInt
  ): TLChannelA = {
    val req = Wire(new TLChannelA())
    req.opcode  := TLOpcode.PutFullData
    req.param   := 0.U
    req.size    := size
    req.source  := source
    req.address := address
    req.mask    := mask
    req.data    := data
    req.corrupt := false.B
    req
  }
}

// ============================================================================
// 简单 TileLink 内存模型（仅供测试）
// ============================================================================
class TileLinkMemory(
  size: Int = 131072,
  addrWidth: Int = 64,
  idWidth: Int = 4
) extends Module {
  val io = IO(new TileLinkUL(addrWidth, idWidth))

  val mem = Mem(size, UInt(64.W))

  // 简化实现：单周期响应（后续可加多周期延迟）
  io.a.ready := io.d.ready  // 背压：有空间时才接受请求

  val req = Mux(io.a.valid, io.a.bits, 0.U.asTypeOf(new TLChannelA()))
  val addr = req.address >> 3  // 转换为 64 位字地址

  // 读
  val rd_data = mem.read(addr)

  // 写
  when(io.a.valid && io.a.ready && req.opcode === TLOpcode.PutFullData) {
    for (i <- 0 until 8) {
      when(req.mask(i)) {
        mem.write(addr, (req.data >> (i * 8))(7, 0) ## mem(addr)((i + 1) * 8 - 1, i * 8))
      }
    }
  }

  // 响应生成
  io.d.valid := RegNext(io.a.valid && io.a.ready)
  io.d.bits.opcode := Mux(
    RegNext(req.opcode === TLOpcode.Get),
    TLOpcode.AccessAckData,
    TLOpcode.AccessAck
  )
  io.d.bits.size   := RegNext(req.size)
  io.d.bits.source := RegNext(req.source)
  io.d.bits.data   := RegNext(rd_data)
  io.d.bits.sink   := 0.U
  io.d.bits.denied := false.B
  io.d.bits.corrupt := false.B
}
