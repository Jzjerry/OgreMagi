package ogremagi

import spinal.core._
import spinal.core.fiber.Fiber
import spinal.lib._
import spinal.lib.bus.tilelink
import spinal.lib.bus.tilelink.fabric.Node
import spinal.lib.com.uart.TilelinkUartFiber
import spinal.lib.misc.{Elf, TilelinkClintFiber}
import spinal.lib.misc.plic.TilelinkPlicFiber
import spinal.lib.system.tag.MemoryConnection
import vexiiriscv.soc.TilelinkVexiiRiscvFiber

/**
 * OgreMagi SoC top-level.
 *
 * Supports three architectural variants under a unified TileLink fabric:
 *   - asym_dual    : BigCore (hart0) on sharedBus + LittleCore (hart1) with physically isolated
 *                    private SRAM (0x4000_0000) and a controlled bridge to sharedBus.
 *   - single_big   : Single BigCore (hart0) baseline.
 *   - sym_dual_big : Two symmetric BigCores (hart0, hart1) sharing sharedBus.
 */
class OgreMagiSoc(val p: OgreMagiParam) extends Component {
  val io = new Bundle {
    val clk        = in Bool()
    val asyncReset = in Bool()
  }

  val sysClkCd = ClockDomain(io.clk, frequency = FixedFrequency(p.systemFrequency))
  val resetCtrl = sysClkCd(new ResetCtrlFiber().addAsyncReset(io.asyncReset, HIGH))

  val system = new ClockingArea(resetCtrl.cd) {
    // -------------------------------------------------------------------------
    // Shared TileLink domain (Big core / IPC / Shared SRAM / Peripherals)
    // -------------------------------------------------------------------------
    val sharedBus = tilelink.fabric.Node()

    val bigCpu = new TilelinkVexiiRiscvFiber(p.bigCore.plugins(hartId = 0))
    sharedBus << bigCpu.buses
    bigCpu.dBus.setDownConnection(a = StreamPipe.S2M)

    // -------------------------------------------------------------------------
    // Optional second core depending on architecture baseline
    // -------------------------------------------------------------------------
    val littleDomain = (p.arch == ArchMode.AsymDual) generate new Area {
      val littleCpu = new TilelinkVexiiRiscvFiber(p.littleCore.plugins(hartId = 1))
      val privBus   = tilelink.fabric.Node()
      privBus << littleCpu.buses
      littleCpu.dBus.setDownConnection(a = StreamPipe.S2M)

      // Physically isolated private SRAM: only reachable from littleCpu
      // TODO: Swap RamFiber to a BlackBox-backed OgreMagiSramFiber for ASIC/Yosys PPA
      val privRam = new tilelink.fabric.RamFiber(p.littlePrivRamBytes)
      privRam.up at 0x40000000L of privBus

      // Controlled bridge from little domain to sharedBus (IPC / shared peripherals)
      val toShared = tilelink.fabric.Node()
      toShared << privBus
      toShared.setUpConnection(a = StreamPipe.HALF, d = StreamPipe.HALF)
      sharedBus << toShared
    }

    val symBig2 = (p.arch == ArchMode.SymDualBig) generate new Area {
      val bigCpu1 = new TilelinkVexiiRiscvFiber(p.bigCore.plugins(hartId = 1))
      sharedBus << bigCpu1.buses
      bigCpu1.dBus.setDownConnection(a = StreamPipe.S2M)
    }

    // -------------------------------------------------------------------------
    // Shared SRAM (0x8000_0000)
    // -------------------------------------------------------------------------
    val sharedRam = new tilelink.fabric.RamFiber(p.sharedRamBytes)
    sharedRam.up at 0x80000000L of sharedBus

    // -------------------------------------------------------------------------
    // Peripherals (CLINT / PLIC / UART)
    // -------------------------------------------------------------------------
    val peripheral = new Area {
      val busXlen = Node()
      busXlen.forceDataWidth(p.bigCore.xlen)
      busXlen << sharedBus
      busXlen.setUpConnection(a = StreamPipe.HALF, d = StreamPipe.HALF)

      val bus32 = Node()
      bus32.forceDataWidth(32)
      bus32 << busXlen

      val clint = new TilelinkClintFiber()
      clint.node at 0x10010000L of busXlen

      val plic = new TilelinkPlicFiber()
      plic.node at 0x10C00000L of bus32

      val uart = new TilelinkUartFiber()
      uart.node at 0x10001000L of bus32
      plic.mapUpInterrupt(1, uart.interrupt)

      // Bind interrupts & timers to all instantiated harts
      bigCpu.bind(plic)
      bigCpu.bind(clint)

      if (p.arch == ArchMode.AsymDual) {
        littleDomain.littleCpu.bind(plic)
        littleDomain.littleCpu.bind(clint)
      }
      if (p.arch == ArchMode.SymDualBig) {
        symBig2.bigCpu1.bind(plic)
        symBig2.bigCpu1.bind(clint)
      }
    }

    val patcher = Fiber patch new Area {
      p.ramElf.foreach(new Elf(_, p.bigCore.xlen).init(sharedRam.thread.logic.mem, 0x80000000L))
      println("[OgreMagiSoc] BigCore memory map:")
      println(MemoryConnection.getMemoryTransfers(bigCpu.dBus).mkString("\n"))
      if (p.arch == ArchMode.AsymDual) {
        println("[OgreMagiSoc] LittleCore memory map:")
        println(MemoryConnection.getMemoryTransfers(littleDomain.littleCpu.dBus).mkString("\n"))
      }
    }
  }
}
