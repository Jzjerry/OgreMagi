// Blackbox stub for Yosys / ASIC synthesis so large SRAM arrays are accounted
// via SRAM compiler / CACTI macro models rather than synthesized as flip-flops.
(* blackbox *)
module ogremagi_sram_sp #(
  parameter int ADDR_WIDTH = 12,
  parameter int DATA_WIDTH = 32,
  parameter int MASK_WIDTH = DATA_WIDTH / 8
) (
  input  logic                  clk,
  input  logic                  en,
  input  logic                  we,
  input  logic [MASK_WIDTH-1:0] wmask,
  input  logic [ADDR_WIDTH-1:0] addr,
  input  logic [DATA_WIDTH-1:0] wdata,
  output logic [DATA_WIDTH-1:0] rdata
);
endmodule
