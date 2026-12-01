package MyCPU.common

import chisel3._
import chisel3.util._

// ============================================================================
// TileLink Parameters
// ============================================================================

case class TileLinkParams(
  addressBits: Int = 64,
  dataBits: Int = 64,        // Stage 2: 64-bit, Stage 6: 128-bit
  sizeBits: Int = 3,
  sourceBits: Int = 4,       // 16 concurrent transactions
  sinkBits: Int = 1,         // Manager-side ID (unused in Stage 2)

  // Derived parameters
  maskBits: Int = -1,        // Auto-calculated as dataBits / 8
  beatBytes: Int = -1        // Auto-calculated as dataBits / 8
) {
  require(dataBits == 64 || dataBits == 128, "dataBits must be 64 or 128")
  require(sourceBits >= 1 && sourceBits <= 8, "sourceBits must be 1-8")

  val maskBitsCalc: Int = if (maskBits == -1) dataBits / 8 else maskBits
  val beatBytesCalc: Int = if (beatBytes == -1) dataBits / 8 else beatBytes

  require(maskBitsCalc == dataBits / 8, "maskBits must equal dataBits / 8")
  require(beatBytesCalc == dataBits / 8, "beatBytes must equal dataBits / 8")
}

// ============================================================================
// TileLink Opcodes (TL-C Complete)
// ============================================================================

object TLOpcodeA {
  val width = 3.W

  // TL-UH Operations (Stage 2 Implementation)
  val Get           = 4.U(width)  // Read request
  val PutFullData   = 0.U(width)  // Full write (all bytes)
  val PutPartialData = 1.U(width) // Partial write (masked)
  val ArithmeticData = 2.U(width) // Atomic arithmetic (AMO)
  val LogicalData   = 3.U(width)  // Atomic logical (AMO)

  // TL-C Operations (Stage 6 Reserved)
  val Intent        = 5.U(width)  // Prefetch hint
  val AcquireBlock  = 6.U(width)  // Cache block acquire
  val AcquirePerm   = 7.U(width)  // Permission-only acquire
}

object TLOpcodeD {
  val width = 3.W

  // TL-UH Responses (Stage 2)
  val AccessAck     = 0.U(width)  // Write/AMO acknowledgment
  val AccessAckData = 1.U(width)  // Read/AMO response with data
  val HintAck       = 2.U(width)  // Hint acknowledgment

  // TL-C Responses (Stage 6 Reserved)
  val Grant         = 4.U(width)  // Cache grant without data
  val GrantData     = 5.U(width)  // Cache grant with data
  val ReleaseAck    = 6.U(width)  // Release acknowledgment
}

object TLOpcodeE {
  val width = 3.W
  val GrantAck = 0.U(width)       // Grant acknowledgment (Stage 6)
}

// ============================================================================
// TileLink Atomic Operations (AMO)
// ============================================================================

object TLAtomicOp {
  val width = 3.W

  // Arithmetic operations
  val MIN  = 0.U(width)  // Signed min
  val MAX  = 1.U(width)  // Signed max
  val MINU = 2.U(width)  // Unsigned min
  val MAXU = 3.U(width)  // Unsigned max
  val ADD  = 4.U(width)  // Add

  // Logical operations
  val XOR  = 0.U(width)  // XOR
  val OR   = 1.U(width)  // OR
  val AND  = 2.U(width)  // AND
  val SWAP = 3.U(width)  // Swap
}

// ============================================================================
// TileLink Channel A (Request)
// ============================================================================

class TileLinkA(implicit p: TileLinkParams) extends Bundle {
  val opcode  = UInt(3.W)                    // Operation code
  val param   = UInt(3.W)                    // Operation parameter (AMO op, grow/shrink)
  val size    = UInt(p.sizeBits.W)           // 2^size bytes (0=1B, 1=2B, 2=4B, 3=8B)
  val source  = UInt(p.sourceBits.W)         // Source ID for response matching
  val address = UInt(p.addressBits.W)        // Request address
  val mask    = UInt(p.maskBitsCalc.W)       // Byte mask (for Put/AMO)
  val data    = UInt(p.dataBits.W)           // Write data (for Put/AMO)
  val corrupt = Bool()                       // Data corruption flag (usually false)
}

// ============================================================================
// TileLink Channel D (Response)
// ============================================================================

class TileLinkD(implicit p: TileLinkParams) extends Bundle {
  val opcode  = UInt(3.W)                    // Response type
  val param   = UInt(2.W)                    // Response parameter (cap/grow/shrink)
  val size    = UInt(p.sizeBits.W)           // 2^size bytes (echo from request)
  val source  = UInt(p.sourceBits.W)         // Source ID (echo from request)
  val sink    = UInt(p.sinkBits.W)           // Manager-side transaction ID
  val denied  = Bool()                       // Access denied flag
  val data    = UInt(p.dataBits.W)           // Read/AMO response data
  val corrupt = Bool()                       // Data corruption flag
}

// ============================================================================
// TileLink Channel E (Grant Acknowledgment)
// ============================================================================

class TileLinkE(implicit p: TileLinkParams) extends Bundle {
  val sink = UInt(p.sinkBits.W)              // Echo sink from Grant/GrantData
}

// ============================================================================
// TileLink Bundle (Complete Interface)
// ============================================================================

class TileLinkC(implicit p: TileLinkParams) extends Bundle {
  val a = Decoupled(new TileLinkA)           // Channel A: Request
  val d = Flipped(Decoupled(new TileLinkD))  // Channel D: Response
  val e = Decoupled(new TileLinkE)           // Channel E: Grant Ack (Stage 6)
}

// ============================================================================
// TileLink Helper Functions
// ============================================================================

object TileLinkHelper {

  // Check if address is naturally aligned for size
  def isAligned(addr: UInt, size: UInt)(implicit p: TileLinkParams): Bool = {
    val alignMask = (1.U << size) - 1.U
    (addr & alignMask) === 0.U
  }

  // Generate byte mask for naturally aligned access
  // size: 0=1B, 1=2B, 2=4B, 3=8B
  // offset: byte offset within the beat (addr[2:0] for 64-bit)
  def maskGen(size: UInt, offset: UInt)(implicit p: TileLinkParams): UInt = {
    val numBytes = p.maskBitsCalc
    val mask = Wire(UInt(numBytes.W))

    // Number of bytes to access: 1 << size
    val accessBytes = 1.U << size

    // Generate shifted mask
    val baseMask = (1.U << accessBytes) - 1.U
    mask := baseMask << offset

    mask
  }

  // Calculate size field from byte count
  // bytes: 1 -> 0, 2 -> 1, 4 -> 2, 8 -> 3
  def sizeFromBytes(bytes: Int): UInt = {
    require(bytes > 0 && bytes <= 8 && isPow2(bytes), "bytes must be power of 2 and <= 8")
    log2Ceil(bytes).U
  }

  def isPow2(x: Int): Boolean = (x & (x - 1)) == 0

  // Extract byte offset from address (for 64-bit: addr[2:0])
  def byteOffset(addr: UInt)(implicit p: TileLinkParams): UInt = {
    addr(log2Ceil(p.beatBytesCalc) - 1, 0)
  }

  // Align address down to beat boundary
  def beatAlign(addr: UInt)(implicit p: TileLinkParams): UInt = {
    val offsetBits = log2Ceil(p.beatBytesCalc)
    Cat(addr(p.addressBits - 1, offsetBits), 0.U(offsetBits.W))
  }
}

// ============================================================================
// TileLink Request Builders (Stage 2 Operations)
// ============================================================================

object TileLinkRequest {

  // Build a Get request (read)
  def get(
    source: UInt,
    address: UInt,
    size: UInt
  )(implicit p: TileLinkParams): TileLinkA = {
    val req = Wire(new TileLinkA)
    req.opcode  := TLOpcodeA.Get
    req.param   := 0.U
    req.size    := size
    req.source  := source
    req.address := address
    req.mask    := 0.U  // Ignored for Get
    req.data    := 0.U  // Ignored for Get
    req.corrupt := false.B
    req
  }

  // Build a PutFullData request (full write)
  def putFull(
    source: UInt,
    address: UInt,
    size: UInt,
    data: UInt
  )(implicit p: TileLinkParams): TileLinkA = {
    val req = Wire(new TileLinkA)
    req.opcode  := TLOpcodeA.PutFullData
    req.param   := 0.U
    req.size    := size
    req.source  := source
    req.address := address
    req.mask    := Fill(p.maskBitsCalc, 1.U)  // All bytes valid
    req.data    := data
    req.corrupt := false.B
    req
  }

  // Build a PutPartialData request (masked write)
  def putPartial(
    source: UInt,
    address: UInt,
    size: UInt,
    mask: UInt,
    data: UInt
  )(implicit p: TileLinkParams): TileLinkA = {
    val req = Wire(new TileLinkA)
    req.opcode  := TLOpcodeA.PutPartialData
    req.param   := 0.U
    req.size    := size
    req.source  := source
    req.address := address
    req.mask    := mask
    req.data    := data
    req.corrupt := false.B
    req
  }

  // Build an ArithmeticData request (AMO arithmetic)
  def arithmetic(
    source: UInt,
    address: UInt,
    size: UInt,
    param: UInt,  // TLAtomicOp.{MIN, MAX, MINU, MAXU, ADD}
    data: UInt
  )(implicit p: TileLinkParams): TileLinkA = {
    val req = Wire(new TileLinkA)
    req.opcode  := TLOpcodeA.ArithmeticData
    req.param   := param
    req.size    := size
    req.source  := source
    req.address := address
    req.mask    := Fill(p.maskBitsCalc, 1.U)
    req.data    := data
    req.corrupt := false.B
    req
  }

  // Build a LogicalData request (AMO logical)
  def logical(
    source: UInt,
    address: UInt,
    size: UInt,
    param: UInt,  // TLAtomicOp.{XOR, OR, AND, SWAP}
    data: UInt
  )(implicit p: TileLinkParams): TileLinkA = {
    val req = Wire(new TileLinkA)
    req.opcode  := TLOpcodeA.LogicalData
    req.param   := param
    req.size    := size
    req.source  := source
    req.address := address
    req.mask    := Fill(p.maskBitsCalc, 1.U)
    req.data    := data
    req.corrupt := false.B
    req
  }
}
