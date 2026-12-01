package com.bnpl.bki.dto;

import java.util.List;

public record BkiExportRunResponse(
        String status,
        int exportedCount,
        int failedCount,
        List<String> generatedPackages
) {}
