package com.example.mapjava.membership;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record UpdateMembershipProductRequest(
        @NotBlank @Size(max = 128) String title,
        @NotNull @Size(max = 500) String description,
        @NotNull @Min(1) @Max(36500) Integer durationDays,
        @NotNull @Min(1) @Max(9999999) Long priceCents
) {}
