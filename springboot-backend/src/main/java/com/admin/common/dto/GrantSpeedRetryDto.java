package com.admin.common.dto;

import lombok.Data;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Positive;
import java.util.List;

@Data
public class GrantSpeedRetryDto {
    @NotNull @Positive private Integer id;
    private List<@NotNull @Positive Long> ruleIds;
}
