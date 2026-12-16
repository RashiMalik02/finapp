package com.finapp.finapp.transactions.dtos;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.finapp.finapp.enums.TransactionType;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.math.BigDecimal;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class TransactionRequest {
    @NotNull(message = "Transaction type is required")
    private TransactionType transactionType;

    @NotNull(message = "Amount is required")
    @DecimalMin(value = "0.01", message = "Amount must be at least 0.01")
    @Digits(integer = 17, fraction = 2, message = "Amount can have at most 2 decimal places")
    private BigDecimal amount;
    @NotBlank(message = "Account number is required")
    private String accountNumber;

    private String description;
    private String destinationAccountNumber; //recieving account number
}
