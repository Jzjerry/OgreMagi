package ogremagi

import spinal.core._
import spinal.core.fiber.Fiber
import spinal.lib._
import spinal.lib.bus.misc.SizeMapping
import spinal.lib.bus.tilelink
import spinal.lib.bus.tilelink.{M2sSupport, M2sTransfers, S2mParameters}
import spinal.lib.bus.tilelink.coherent.{CacheFiber, HubFiber}
import spinal.lib.bus.tilelink.fabric.{Node, SlaveBus}
import spinal.lib.com.uart.TilelinkUartFiber
import spinal.lib.misc.{Elf, TilelinkClintFiber}
import spinal.lib.misc.plic.TilelinkPlicFiber
import spinal.lib.system.tag.{MemoryConnection, PMA}
import vexiiriscv.ParamSimple
import vexiiriscv.soc.TilelinkVexiiRiscvFiber

/**
 * OgreMagi SoC top-level with asymmetric L1 caches and a shared coherent L2.
 *
 * TileLink fabric topology:
 *   - Coherent path : cpu.{iBus, lsuL1Bus} -> cBus -> Shared L2 (CacheFiber / HubFiber) -> mBus -> sharedRam
 *   - Uncached IO   : cpu.dBus -> ioBus -> busXlen / bus32 -> CLINT, PLIC, UART
 *
 * Supported architecture baselines:
 *   - asym_dual    : BigCore (hart0, 16 KiB L1I/L1D) + LittleCore (hart1, 4 KiB L1I/L1D) + Shared L2
 *   - single_big   : Single BigCore (hart0) + L2
 *   - sym_dual_big : Two symmetric BigCores (hart0, hart1) + Shared L2
 */
class OgreMagiSoc(val p: OgreMagiParam) extends Component {
  val io = new Bundle {
    val clk        = in Bool()
    val asyncReset = in Bool()
  }

  val sysClkCd  = ClockDomain(io.clk, frequency = FixedFrequency(p.systemFrequency))
  val resetCtrl = sysClkCd(new ResetCtrlFiber().addAsyncReset(io.asyncReset, HIGH))

  val system = new ClockingArea(resetCtrl.cd) {
    val mainDataWidth = p.bigCore.memDataWidth max p.littleCore.memDataWidth

    // -------------------------------------------------------------------------
    // Instantiate cores according to selected architecture baseline
    // -------------------------------------------------------------------------
    val coreSpecs: Seq[(String, ParamSimple, Int)] = p.arch match {
      case ArchMode.AsymDual =>
        Seq(("big", p.bigCore, 0), ("little", p.littleCore, 1))
      case ArchMode.SingleBig =>
        Seq(("big", p.bigCore, 0))
      case ArchMode.SymDualBig =>
        Seq(("big0", p.bigCore, 0), ("big1", p.bigCore, 1))
    }

    val cpus = coreSpecs.map { case (tag, coreParam, hartId) =>
      val cpu = new TilelinkVexiiRiscvFiber(coreParam.plugins(hartId = hartId)).setName(s"cpu_$tag")
      cpu.iBus.setDownConnection { (down, up) =>
        down.a << up.a.halfPipe().halfPipe()
        up.d << down.d.m2sPipe()
      }
      cpu.lsuL1Bus.setDownConnection(
        a = StreamPipe.HALF,
        b = StreamPipe.HALF_KEEP,
        c = StreamPipe.FULL,
        d = StreamPipe.M2S_KEEP,
        e = StreamPipe.HALF
      )
      cpu.dBus.setDownConnection(a = StreamPipe.HALF, d = StreamPipe.M2S_KEEP)
      (tag, cpu)
    }

    // -------------------------------------------------------------------------
    // Split Coherent Memory Bus (cBus -> L2 -> mBus) & Uncached IO Bus (ioBus)
    // -------------------------------------------------------------------------
    val cBus  = Node()
    val mBus  = Node()
    val ioBus = Node()

    mBus.forceDataWidth(mainDataWidth)
    ioBus.setUpConnection(a = StreamPipe.HALF, d = StreamPipe.NONE)

    for ((_, cpu) <- cpus) {
      cBus << List(cpu.iBus, cpu.lsuL1Bus)
      ioBus << List(cpu.dBus)
    }

    // Shared Coherent L2 Cache (or directory-only HubFiber if l2Bytes == 0)
    val l2 = (p.l2Bytes > 0) generate new Area {
      val cache = new CacheFiber(withCtrl = false)
      cache.parameter.cacheWays     = p.l2Ways
      cache.parameter.cacheBytes    = p.l2Bytes.toInt
      cache.parameter.readProcessAt = 2 + (p.l2Bytes >= 512 * 1024).toInt

      cache.up << cBus
      cache.up.setUpConnection(a = StreamPipe.FULL, c = StreamPipe.FULL, d = StreamPipe.FULL)
      cache.down.setDownConnection(d = StreamPipe.S2M)
      cache.down.forceDataWidth(mainDataWidth)
      mBus << cache.down
    }

    val hub = (p.l2Bytes == 0) generate new Area {
      val coherentHub = new HubFiber()
      coherentHub.up << cBus
      coherentHub.up.setUpConnection(a = StreamPipe.FULL, c = StreamPipe.FULL)
      coherentHub.down.forceDataWidth(mainDataWidth)
      mBus << coherentHub.down
    }

    // -------------------------------------------------------------------------
    // Main Shared Memory (0x8000_0000) behind Shared L2
    // -------------------------------------------------------------------------
    val sharedRam = (!p.withExtMem) generate new tilelink.fabric.RamFiber(p.sharedRamBytes)
    if (!p.withExtMem) {
      sharedRam.up at 0x80000000L of mBus
    }

    val extMem = p.withExtMem generate new Area {
      val bus = new SlaveBus(
        M2sSupport(
          transfers = M2sTransfers.allGetPut,
          dataWidth = mainDataWidth,
          addressWidth = 31
        ),
        S2mParameters.none()
      )
      bus.node at SizeMapping(0x80000000L, 0x80000000L) of mBus
      bus.node.addTags(PMA.MAIN, PMA.EXECUTABLE)
    }

    // -------------------------------------------------------------------------
    // Uncached Peripherals (CLINT / PLIC / UART + optional simHost) on ioBus
    // -------------------------------------------------------------------------
    val peripheral = new Area {
      val busXlen = Node()
      busXlen.forceDataWidth(p.bigCore.xlen)
      busXlen << ioBus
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

      // Simulation-only PeripheralEmulator portal (0x1000_0000..0x1000_0fff, compatible with NaxSoftware)
      val simHost = p.withSimHost generate new Area {
        val bus = new SlaveBus(
          M2sSupport(
            transfers = M2sTransfers.allGetPut,
            dataWidth = 32,
            addressWidth = 12
          ),
          S2mParameters.none()
        )
        bus.node at SizeMapping(0x10000000L, 0x1000L) of bus32
      }

      for ((_, cpu) <- cpus) {
        cpu.bind(plic)
        cpu.bind(clint)
      }
    }

    val patcher = Fiber patch new Area {
      if (!p.withExtMem) {
        p.ramElf.foreach(new Elf(_, p.bigCore.xlen).init(sharedRam.thread.logic.mem, 0x80000000L))
      }
      for ((tag, cpu) <- cpus) {
        println(s"[OgreMagiSoc] Core '$tag' cached (L1D) memory map:")
        println(MemoryConnection.getMemoryTransfers(cpu.lsuL1Bus).mkString("\n"))
        println(s"[OgreMagiSoc] Core '$tag' uncached (IO) memory map:")
        println(MemoryConnection.getMemoryTransfers(cpu.dBus).mkString("\n"))
      }
    }
  }
}
