package com.apal.orderservice.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class OrderRequest {

    // @Valid cascades validation into each line item; @NotEmpty rejects both a
    // missing list (a bare "{}" body) and an empty one.
    @NotEmpty(message = "orderLineItemsDtoList must contain at least one item")
    private List<@Valid OrderLineItemsDto> orderLineItemsDtoList;
}
