# Thin convenience wrapper around FuseSoC & SpinalHDL (SSOT remains in *.core files)
# Recommended environment: conda activate mico_env

FUSESOC    ?= fusesoc
SBT        ?= sbt
CORE       ?= ogremagi:sys:ogremagi:0.1.0

# Architecture variant: asym_dual (default) | single_big | sym_dual_big
ARCH       ?= asym_dual
MAX_CYCLES ?= 100000
ELF        ?=
TRACE      ?=

ifeq ($(ARCH),single_big)
  ARCH_FLAG := --flag=arch_single_big
else ifeq ($(ARCH),sym_dual_big)
  ARCH_FLAG := --flag=arch_sym_dual
else
  ARCH_FLAG :=
endif

SIM_ARGS := --max_cycles=$(MAX_CYCLES)
ifneq ($(ELF),)
  SIM_ARGS += --elf=$(ELF)
endif
ifneq ($(TRACE),)
  SIM_ARGS += --trace
endif

.PHONY: help rtl lint sim-build sim-run sim synth perf perf-big perf-little clean

help:
	@echo "OgreMagi build & evaluation targets (activate 'mico_env' first):"
	@echo "  make rtl         [ARCH=asym_dual|single_big|sym_dual_big]  Generate Verilog directly via sbt"
	@echo "  make lint        [ARCH=...]                                Run Verilator lint via FuseSoC"
	@echo "  make sim-build   [ARCH=...]                                Build Verilator simulator via FuseSoC"
	@echo "  make sim-run     [ARCH=...] [ELF=...] [TRACE=1]            Run existing Verilator simulator"
	@echo "  make sim         [ARCH=...] [ELF=...] [TRACE=1]            Build and run simulation"
	@echo "  make synth       [ARCH=...]                                Run Yosys synthesis via FuseSoC"
	@echo "  make perf        [BENCH=all|coremark|dhrystone]            Run Big & Little standalone perf benchmarks"
	@echo "  make perf-big    [BENCH=...]                               Run BigCore standalone perf benchmark"
	@echo "  make perf-little [BENCH=...]                               Run LittleCore standalone perf benchmark"
	@echo "  make clean                                                 Remove FuseSoC build & generated outputs"

BENCH ?= all

rtl:
	cd hw && SPINALHDL_PATH=$(abspath hw/cpu/ext/SpinalHDL) $(SBT) -batch "ogremagi/runMain ogremagi.OgreMagiGen --arch=$(ARCH) --out-dir=../build/rtl_$(ARCH)"

lint:
	$(FUSESOC) run --target=lint $(ARCH_FLAG) $(CORE)

sim-build:
	$(FUSESOC) run --target=sim --build-only $(ARCH_FLAG) $(CORE)

sim-run:
	$(FUSESOC) run --target=sim --run-only $(ARCH_FLAG) $(CORE) $(SIM_ARGS)

sim:
	$(FUSESOC) run --target=sim $(ARCH_FLAG) $(CORE) $(SIM_ARGS)

synth:
	$(FUSESOC) run --target=synth_yosys $(ARCH_FLAG) $(CORE)

perf:
	python3 scripts/run_perf_bench.py --core=all --bench=$(BENCH)

perf-big:
	python3 scripts/run_perf_bench.py --core=big --bench=$(BENCH)

perf-little:
	python3 scripts/run_perf_bench.py --core=little --bench=$(BENCH)

clean:
	rm -rf build/
