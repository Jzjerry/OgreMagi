package ogremagi

import spinal.core._
import vexiiriscv.ParamSimple

import java.io.File

object ArchMode extends Enumeration {
  type Mode = Value
  val AsymDual   = Value("asym_dual")    // Big + Little (with isolated Little private SRAM)
  val SingleBig  = Value("single_big")   // Single Big core baseline (time-multiplexed)
  val SymDualBig = Value("sym_dual_big") // Symmetric Dual-Big baseline
}

class OgreMagiParam {
  var arch: ArchMode.Mode = ArchMode.AsymDual
  var systemFrequency     = 100 MHz
  var sharedRamBytes      = 64 KiB
  var littlePrivRamBytes  = 32 KiB
  var ramElf              = Option.empty[File]
  var withDebug           = false

  // Big core (System 2 / Brain): dual-issue capable, wider low-bit/mixed-precision host
  val bigCore = new ParamSimple()
  // Little core (System 1 / Cerebellum): lean in-order, deterministic latency, private SRAM
  val littleCore = new ParamSimple()

  def applyDefaultCoreConfigs(): Unit = {
    // Big core defaults (System 2 / Brain): dual-issue + branch prediction + late ALU
    bigCore.xlen                 = 32
    bigCore.addISA("m", "c")
    bigCore.decoders             = 2
    bigCore.lanes                = 2
    bigCore.allowBypassFrom      = 0
    bigCore.withLateAlu          = true
    bigCore.withBtb              = true
    bigCore.withGShare           = true
    bigCore.withRas              = true
    bigCore.withAlignerBuffer    = true
    bigCore.withDispatcherBuffer = true
    bigCore.fetchForkAt          = 1
    bigCore.lsuPmaAt             = 1
    bigCore.lsuForkAt            = 1
    bigCore.relaxedBranch        = true
    bigCore.resetVector          = 0x80000000L

    // Little core defaults (System 1 / Cerebellum): lean deterministic single-issue
    littleCore.xlen          = 32
    littleCore.addISA("m", "c")
    littleCore.decoders      = 1
    littleCore.lanes         = 1
    littleCore.allowBypassFrom = 0
    littleCore.fetchForkAt   = 1
    littleCore.lsuPmaAt      = 1
    littleCore.lsuForkAt     = 1
    littleCore.relaxedBranch = true
    littleCore.resetVector   = 0x40000000L
  }

  applyDefaultCoreConfigs()
  legalize()

  def addOptions(parser: scopt.OptionParser[Unit]): Unit = {
    import parser._
    opt[String]("arch")
      .text("SoC architecture variant: asym_dual | single_big | sym_dual_big")
      .action { (v, _) => arch = ArchMode.withName(v) }
    opt[Int]("shared-ram-kb")
      .text("Shared SRAM size in KiB")
      .action { (v, _) => sharedRamBytes = v KiB }
    opt[Int]("little-priv-ram-kb")
      .text("Little core isolated private SRAM size in KiB (asym_dual only)")
      .action { (v, _) => littlePrivRamBytes = v KiB }
    opt[String]("ram-elf")
      .text("Optional ELF file to preload into shared SRAM")
      .action { (v, _) => ramElf = Some(new File(v)) }
    opt[Boolean]("with-debug")
      .text("Enable RISC-V Debug Module")
      .action { (v, _) => withDebug = v }
  }

  def legalize(): Unit = {
    bigCore.privParam.withDebug    = withDebug
    littleCore.privParam.withDebug = withDebug
    bigCore.fixIsaParams()
    littleCore.fixIsaParams()
  }
}
