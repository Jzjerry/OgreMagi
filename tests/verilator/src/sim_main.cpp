#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <memory>
#include <string>

#include "VOgreMagiSoc.h"
#include "verilated.h"
#include "verilated_fst_c.h"

namespace {

struct SimConfig {
  uint64_t max_cycles = 100000;
  bool trace = false;
  std::string elf_path;
};

SimConfig parse_args(int argc, char** argv) {
  SimConfig cfg;
  for (int i = 1; i < argc; ++i) {
    std::string arg(argv[i]);
    if (arg == "--trace" || arg == "--trace=1" || arg == "--trace=true" || arg == "--trace=True") {
      cfg.trace = true;
    } else if (arg == "--trace=0" || arg == "--trace=false" || arg == "--trace=False") {
      cfg.trace = false;
    } else if (arg.rfind("--max_cycles=", 0) == 0) {
      cfg.max_cycles = std::stoull(arg.substr(13));
    } else if (arg.rfind("--elf=", 0) == 0) {
      cfg.elf_path = arg.substr(6);
    }
  }
  return cfg;
}

}  // namespace

int main(int argc, char** argv) {
  Verilated::commandArgs(argc, argv);
  const SimConfig cfg = parse_args(argc, argv);

  auto contextp = std::make_unique<VerilatedContext>();
  contextp->traceEverOn(cfg.trace);

  auto top = std::make_unique<VOgreMagiSoc>(contextp.get(), "TOP");

  std::unique_ptr<VerilatedFstC> tfp;
  if (cfg.trace) {
    tfp = std::make_unique<VerilatedFstC>();
    top->trace(tfp.get(), 99);
    tfp->open("ogremagi.fst");
  }

  if (!cfg.elf_path.empty()) {
    std::cout << "[sim_main] Note: ELF runtime loader hook reserved for: "
              << cfg.elf_path << std::endl;
  }

  // Assert asynchronous reset for a few cycles
  top->io_clk = 0;
  top->io_asyncReset = 1;

  uint64_t cycle = 0;
  auto tick = [&]() {
    top->io_clk = 0;
    top->eval();
    if (tfp) tfp->dump(contextp->time());
    contextp->timeInc(5);

    top->io_clk = 1;
    top->eval();
    if (tfp) tfp->dump(contextp->time());
    contextp->timeInc(5);
    ++cycle;
  };

  for (int i = 0; i < 8; ++i) {
    tick();
  }
  top->io_asyncReset = 0;

  while (cycle < cfg.max_cycles && !contextp->gotFinish()) {
    tick();
  }

  std::cout << "[sim_main] Finished after " << cycle << " cycles." << std::endl;

  if (tfp) {
    tfp->close();
  }
  top->final();
  return 0;
}
