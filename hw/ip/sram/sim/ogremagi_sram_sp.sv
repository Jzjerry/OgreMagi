`timescale 1ns/1ps

// Behavioral single-port SRAM model for Verilator / RTL simulation.
// Designed to back OgreMagi private & shared SRAM BlackBoxes.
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
  localparam int DEPTH = 1 << ADDR_WIDTH;
  logic [DATA_WIDTH-1:0] mem [0:DEPTH-1];

  always_ff @(posedge clk) begin
    if (en) begin
      if (we) begin
        for (int b = 0; b < MASK_WIDTH; b++) begin
          if (wmask[b]) begin
            mem[addr][b*8 +: 8] <= wdata[b*8 +: 8];
          end
        end
      end
      rdata <= mem[addr];
    end
  end
endmodule
