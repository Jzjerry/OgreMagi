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

.PHONY: help rtl lint sim-build sim-run sim soc-sim test-dual synth perf perf-big perf-little dse-dry dse clean

help:
	@echo "OgreMagi build & evaluation targets (activate 'mico_env' first):"
	@echo "  make rtl         [CONFIG=specs/presets/asym_dual.yaml]     Generate Verilog directly via sbt"
	@echo "  make lint        [ARCH=...] [CONFIG=...]                   Run Verilator lint via FuseSoC"
	@echo "  make sim-build   [ARCH=...] [CONFIG=...]                   Build Verilator simulator via FuseSoC"
	@echo "  make sim-run     [ARCH=...] [ELF=...] [TRACE=1]            Run existing Verilator simulator"
	@echo "  make sim         [ARCH=...] [ELF=...] [TRACE=1]            Build and run FuseSoC simulation"
	@echo "  make soc-sim     [CONFIG=...] [ELF=...] [SOC_SIM_ARGS=...] Run SpinalSim full-SoC sim (OgreMagiSim)"
	@echo "  make test-dual   [CONFIG=...] [SOC_SIM_ARGS=...]           Build & run dual-core coherency/IPC test"
	@echo "  make synth       [ARCH=...] [CONFIG=...]                   Run Yosys synthesis via FuseSoC"
	@echo "  make perf        [CONFIG=...] [BENCH=all|coremark|dhrystone] Run Big & Little standalone perf benchmarks"
	@echo "  make perf-big    [CONFIG=...] [BENCH=...]                  Run BigCore standalone perf benchmark"
	@echo "  make perf-little [CONFIG=...] [BENCH=...]                  Run LittleCore standalone perf benchmark"
	@echo "  make dse-dry     [DSE_SPEC=specs/dse/example_cache_sweep.yaml] Dry-run DSE space expansion & validation"
	@echo "  make dse         [DSE_SPEC=...] [DSE_ARGS=--resume]        Run Design Space Exploration sweep"
	@echo "  make clean                                                 Remove FuseSoC build & generated outputs"

BENCH        ?= all
L2_KB        ?=
CONFIG       ?=
SOC_SIM_ARGS ?=
DSE_SPEC     ?= specs/dse/example_cache_sweep.yaml
DSE_ARGS     ?=

CONFIG_FLAG       := $(if $(CONFIG),--config=$(abspath $(CONFIG)),)
L2_FLAG           := $(if $(L2_KB),--l2-kb=$(L2_KB),)
FUSESOC_ENV       := $(if $(CONFIG),OGREMAGI_CONFIG=$(abspath $(CONFIG)),)
SOC_SIM_ELF_FLAG  := $(if $(ELF),--load-elf=$(abspath $(ELF)),)
SOC_SIM_WAVE_FLAG := $(if $(TRACE),--trace-wave,)

rtl:
	cd hw && SPINALHDL_PATH=$(abspath hw/cpu/ext/SpinalHDL) $(SBT) -batch "ogremagi/runMain ogremagi.OgreMagiGen $(CONFIG_FLAG) --arch=$(ARCH) $(L2_FLAG) --out-dir=../build/rtl_$(ARCH)"

lint:
	$(FUSESOC_ENV) $(FUSESOC) run --target=lint $(ARCH_FLAG) $(CORE)

sim-build:
	$(FUSESOC_ENV) $(FUSESOC) run --target=sim --build-only $(ARCH_FLAG) $(CORE)

sim-run:
	$(FUSESOC_ENV) $(FUSESOC) run --target=sim --run-only $(ARCH_FLAG) $(CORE) $(SIM_ARGS)

sim:
	$(FUSESOC_ENV) $(FUSESOC) run --target=sim $(ARCH_FLAG) $(CORE) $(SIM_ARGS)

soc-sim:
	cd hw && SPINALHDL_PATH=$(abspath hw/cpu/ext/SpinalHDL) $(SBT) -batch "ogremagi/runMain ogremagi.OgreMagiSim $(CONFIG_FLAG) --arch=$(ARCH) $(L2_FLAG) $(SOC_SIM_ELF_FLAG) $(SOC_SIM_WAVE_FLAG) $(SOC_SIM_ARGS)"

test-dual:
	$(MAKE) -C sw/tests/dual_coherency
	$(MAKE) soc-sim ARCH=asym_dual ELF=sw/build/dual_coherency.elf SOC_SIM_ARGS="--pass-policy=all --print-stats --timeout-cycles=500000 $(SOC_SIM_ARGS)"

synth:
	$(FUSESOC_ENV) $(FUSESOC) run --target=synth_yosys $(ARCH_FLAG) $(CORE)

perf:
	python3 scripts/run_perf_bench.py --core=all --bench=$(BENCH) $(CONFIG_FLAG)

perf-big:
	python3 scripts/run_perf_bench.py --core=big --bench=$(BENCH) $(CONFIG_FLAG)

perf-little:
	python3 scripts/run_perf_bench.py --core=little --bench=$(BENCH) $(CONFIG_FLAG)

dse-dry:
	python3 scripts/dse/run_dse.py --spec=$(DSE_SPEC) --dry-run $(DSE_ARGS)

dse:
	python3 scripts/dse/run_dse.py --spec=$(DSE_SPEC) $(DSE_ARGS)

clean:
	rm -rf build/
