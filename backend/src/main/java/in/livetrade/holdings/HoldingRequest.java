package in.livetrade.holdings;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;

public record HoldingRequest(
    @NotBlank
    @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9.&-]{0,19}$", message = "Invalid NSE symbol")
    String symbol,

    @NotBlank
    @Size(max = 120)
    String displayName,

    @Size(max = 80)
    String sector,

    @Min(1)
    Integer qty,

    @DecimalMin("0.01")
    BigDecimal avgBuyPrice,

    @DecimalMin("0.01")
    BigDecimal recordedPrice,

    LocalDate recordedDate,

    Boolean confirmed
) {}
