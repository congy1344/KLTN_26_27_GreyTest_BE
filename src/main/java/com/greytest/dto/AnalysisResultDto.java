package com.greytest.dto;

import java.util.List;

public record AnalysisResultDto(
        Long projectId,
        String projectName,
        String status,
        int totalClasses,
        int totalMethods,
        int totalEndpoints,
        int totalRelations,
        int totalControllerServiceRelations,
        int existingTestFiles,
        int totalProductionFiles,
        int parsedProductionFiles,
        int failedParseFiles,
        List<String> failedParseFilePaths,
        List<JavaClassDto> classes,
        List<ServiceRelationDto> relations,
        List<ControllerServiceRelationDto> controllerServiceRelations,
        List<String> preflightWarnings
) {
    public AnalysisResultDto(
            Long projectId,
            String projectName,
            String status,
            int totalClasses,
            int totalMethods,
            int totalEndpoints,
            int totalRelations,
            int totalControllerServiceRelations,
            int existingTestFiles,
            int totalProductionFiles,
            int parsedProductionFiles,
            int failedParseFiles,
            List<String> failedParseFilePaths,
            List<JavaClassDto> classes,
            List<ServiceRelationDto> relations,
            List<ControllerServiceRelationDto> controllerServiceRelations) {
        this(projectId, projectName, status, totalClasses, totalMethods, totalEndpoints, totalRelations,
                totalControllerServiceRelations, existingTestFiles, totalProductionFiles, parsedProductionFiles,
                failedParseFiles, failedParseFilePaths, classes, relations, controllerServiceRelations, List.of());
    }
}
