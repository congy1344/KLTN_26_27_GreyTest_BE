package com.greytest.service;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.greytest.dto.CoverageGapDto;
import com.greytest.dto.CoverageReportDto;
import com.greytest.dto.ServiceCoverageDto;
import com.greytest.entity.CoverageDetail;
import com.greytest.entity.CoverageReport;
import com.greytest.entity.JavaClass;
import com.greytest.entity.JavaMethod;
import com.greytest.entity.Project;
import com.greytest.entity.TestPlan;
import com.greytest.entity.enums.ClassType;
import com.greytest.entity.enums.ProjectStatus;
import com.greytest.entity.enums.ReviewStatus;
import com.greytest.exception.InvalidProjectStatusException;
import com.greytest.exception.ProjectNotFoundException;
import com.greytest.exception.StorageException;
import com.greytest.repository.BusinessRuleRepository;
import com.greytest.repository.CoverageDetailRepository;
import com.greytest.repository.CoverageReportRepository;
import com.greytest.repository.JavaClassRepository;
import com.greytest.repository.JavaMethodRepository;
import com.greytest.repository.ProjectRepository;
import com.greytest.repository.TestCaseRepository;
import com.greytest.repository.TestPlanCoveredRuleRepository;
import com.greytest.repository.TestPlanRepository;
import com.greytest.service.coverage.JacocoXmlParser;
import com.greytest.service.coverage.JacocoXmlParser.ParsedClass;
import com.greytest.service.coverage.JacocoXmlParser.ParsedMethod;
import com.greytest.service.coverage.JacocoXmlParser.ParsedReport;
import com.greytest.service.storage.FileStorageService;

import lombok.extern.slf4j.Slf4j;

/**
 * Xử lý coverage: parse jacoco.xml user upload, lưu report + detail,
 * tính requirement coverage và phát hiện coverage gap.
 */
@Slf4j
@Service
public class CoverageService {

    // Ngưỡng gate hiển thị ở frontend: line >= 80%, branch >= 70%
    private static final BigDecimal LINE_THRESHOLD = BigDecimal.valueOf(80);
    private static final BigDecimal BRANCH_THRESHOLD = BigDecimal.valueOf(70);
    private static final BigDecimal HIGH_RISK_THRESHOLD = BigDecimal.valueOf(60);

    private final JacocoXmlParser parser;
    private final CoverageReportRepository reports;
    private final CoverageDetailRepository details;
    private final JavaClassRepository classes;
    private final JavaMethodRepository methods;
    private final BusinessRuleRepository rules;
    private final TestPlanRepository plans;
    private final TestPlanCoveredRuleRepository coveredRules;
    private final TestCaseRepository cases;
    private final ProjectRepository projects;
    private final FileStorageService storage;
    private ServiceScopeResolver scopeResolver;
    private ServicePipelineStatusService scopedStatuses;

    public CoverageService(JacocoXmlParser parser, CoverageReportRepository reports,
            CoverageDetailRepository details, JavaClassRepository classes, JavaMethodRepository methods,
            BusinessRuleRepository rules, TestPlanRepository plans, TestPlanCoveredRuleRepository coveredRules,
            TestCaseRepository cases, ProjectRepository projects, FileStorageService storage) {
        this.parser = parser;
        this.reports = reports;
        this.details = details;
        this.classes = classes;
        this.methods = methods;
        this.rules = rules;
        this.plans = plans;
        this.coveredRules = coveredRules;
        this.cases = cases;
        this.projects = projects;
        this.storage = storage;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CoverageService(JacocoXmlParser parser, CoverageReportRepository reports,
            CoverageDetailRepository details, JavaClassRepository classes, JavaMethodRepository methods,
            BusinessRuleRepository rules, TestPlanRepository plans, TestPlanCoveredRuleRepository coveredRules,
            TestCaseRepository cases, ProjectRepository projects, FileStorageService storage,
            ServiceScopeResolver scopeResolver, ServicePipelineStatusService scopedStatuses) {
        this(parser, reports, details, classes, methods, rules, plans, coveredRules, cases, projects, storage);
        this.scopeResolver = scopeResolver;
        this.scopedStatuses = scopedStatuses;
    }

    @Transactional
    public CoverageReportDto upload(Long projectId, String servicePath, MultipartFile file) {
        return upload(projectId, scopeResolver.resolve(projectId, servicePath), file);
    }


    @Transactional
    public CoverageReportDto upload(Long projectId, MultipartFile file) {
        return upload(projectId, (ServiceScopeResolver.ServiceScope) null, file);
    }

    private CoverageReportDto upload(Long projectId, ServiceScopeResolver.ServiceScope scope, MultipartFile file) {
        Project project = ensure(projectId);
        if (scope == null) {
            if (project.getStatus() != ProjectStatus.TEST_GENERATED
                    && project.getStatus() != ProjectStatus.COVERAGE_ANALYZED
                    && project.getStatus() != ProjectStatus.COMPLETED) {
                throw new InvalidProjectStatusException("Chỉ upload coverage sau khi đã sinh Unit Test.");
            }
        } else {
            ProjectStatus status = scopedStatuses.status(projectId, scope);
            if (status != ProjectStatus.TEST_GENERATED && status != ProjectStatus.COVERAGE_ANALYZED
                    && status != ProjectStatus.COMPLETED
                    && !scopedStatuses.onlyUnitTestsMissing(projectId, scope, ProjectStatus.TEST_GENERATED)) {
                throw new InvalidProjectStatusException("Module chỉ upload coverage sau khi đã duyệt BR và sinh đủ Test Plan, Test Case, Unit Test.");
            }
        }
        Path xmlPath = storage.storeCoverageXml(projectId, file);
        ParsedReport parsed = parseStoredXml(xmlPath);

        CoverageReport report = new CoverageReport();
        report.setProjectId(projectId);
        report.setTotalLines(parsed.totalLines());
        report.setCoveredLines(parsed.coveredLines());
        report.setTotalBranches(parsed.totalBranches());
        report.setServicePath(scope == null ? "." : scope.servicePath());
        report.setCoveredBranches(parsed.coveredBranches());
        report.setLineCoverage(percent(parsed.coveredLines(), parsed.totalLines()));
        report.setBranchCoverage(percent(parsed.coveredBranches(), parsed.totalBranches()));
        report.setRequirementCoverage(calculateRequirementCoverage(projectId, scope));
        report.setXmlFilePath(xmlPath.toString());
        reports.save(report);

        List<CoverageDetail> saved = details.saveAll(matchMethods(projectId, scope, report.getId(), parsed.methods()));
        // Upload lại vẫn giữ status COMPLETED nếu project đã hoàn tất
        if (project.getStatus() != ProjectStatus.COMPLETED) {
            project.setStatus(ProjectStatus.COVERAGE_ANALYZED);
            projects.save(project);
        }
        return toDto(report, saved, projectId, scope);
    }

    @Transactional(readOnly = true)
    public Optional<CoverageReportDto> latest(Long projectId) {
        ensure(projectId);
        return reports.findTopByProjectIdOrderByIdDesc(projectId)
                .map(report -> toDto(report, details.findByReportId(report.getId()), projectId, null));
    }

    @Transactional(readOnly = true)
    public Optional<CoverageReportDto> latest(Long projectId, String servicePath) {
        ServiceScopeResolver.ServiceScope scope = scopeResolver.resolve(projectId, servicePath);
        return reportsForScope(projectId, scope).stream()
                .max(Comparator.comparing(CoverageReport::getId))
                .map(report -> toDto(report, details.findByReportId(report.getId()), projectId, scope));
    }

    @Transactional(readOnly = true)
    public List<CoverageReportDto> history(Long projectId, String servicePath) {
        ServiceScopeResolver.ServiceScope scope = scopeResolver.resolve(projectId, servicePath);
        return reportsForScope(projectId, scope).stream()
                .map(report -> toDto(report, details.findByReportId(report.getId()), projectId, scope))
                .toList();
    }

    private List<CoverageReport> reportsForScope(
            Long projectId,
            ServiceScopeResolver.ServiceScope scope) {
        List<CoverageReport> scopedReports = new ArrayList<>(
                reports.findByProjectIdAndServicePath(projectId, scope.servicePath()));
        // V20 không thể suy ra module path từ coverage_report cũ. Với project chỉ có
        // một nested module, report "." chắc chắn thuộc module duy nhất đó.
        if (!".".equals(scope.servicePath()) && scopeResolver.listScopes(projectId).size() == 1) {
            scopedReports.addAll(reports.findByProjectIdAndServicePath(projectId, "."));
        }
        return scopedReports.stream()
                .sorted(Comparator.comparing(CoverageReport::getId))
                .toList();
    }


    /** % Business Rule đã duyệt có ít nhất 1 Test Case (qua test_plan_covered_rule). */
    @Transactional(readOnly = true)
    public BigDecimal calculateRequirementCoverage(Long projectId) {
        return calculateRequirementCoverage(projectId, (ServiceScopeResolver.ServiceScope) null);
    }

    @Transactional(readOnly = true)
    public BigDecimal calculateRequirementCoverage(Long projectId, String servicePath) {
        return calculateRequirementCoverage(projectId, scopeResolver.resolve(projectId, servicePath));
    }

    private BigDecimal calculateRequirementCoverage(
            Long projectId,
            ServiceScopeResolver.ServiceScope scope) {
        var approvedRules = rules.findByProjectIdAndStatus(projectId, ReviewStatus.APPROVED).stream()
                .filter(rule -> scope == null || (rule.getMethodId() != null && scope.methodIds().contains(rule.getMethodId())))
                .toList();
        if (approvedRules.isEmpty()) {
            return BigDecimal.valueOf(100).setScale(2, RoundingMode.HALF_UP);
        }
        Set<Long> approvedRuleIds = approvedRules.stream().map(com.greytest.entity.BusinessRule::getId).collect(Collectors.toSet());
        List<Long> planIdsWithCases = plans.findByProjectId(projectId).stream()
                .map(TestPlan::getId)
                .filter(planId -> !cases.findByTestPlanId(planId).isEmpty())
                .toList();
        Set<Long> coveredRuleIds = planIdsWithCases.isEmpty() ? Set.of()
                : coveredRules.findByTestPlanIdIn(planIdsWithCases).stream()
                        .map(link -> link.getBusinessRuleId())
                        .collect(Collectors.toSet());
        long covered = approvedRules.stream().filter(rule -> coveredRuleIds.contains(rule.getId())).count();
        return percent((int) covered, approvedRules.size());
    }

    /**
     * Khớp method trong jacoco.xml với java_method đã phân tích: theo qualifiedName
     * của class + tên method, khử overload bằng vị trí dòng. Method không khớp thì
     * bỏ qua (không có tên hiển thị); tổng coverage vẫn đúng nhờ counter cấp report.
     */
    private List<CoverageDetail> matchMethods(Long projectId, ServiceScopeResolver.ServiceScope scope, Long reportId, List<ParsedMethod> parsedMethods) {
        Map<String, Long> classIdByName = classes.findByProjectId(projectId).stream().filter(javaClass->scope==null||scope.classIds().contains(javaClass.getId()))
                .collect(Collectors.toMap(JavaClass::getQualifiedName, JavaClass::getId, (a, b) -> a));
        List<Long> classIds = List.copyOf(new HashSet<>(classIdByName.values()));
        Map<Long, List<JavaMethod>> methodsByClassId = classIds.isEmpty() ? Map.of()
                : methods.findByClassIdIn(classIds).stream().collect(Collectors.groupingBy(JavaMethod::getClassId));
        return parsedMethods.stream()
                .map(pm -> toDetail(pm, reportId, findMethod(pm, classIdByName, methodsByClassId)))
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    private JavaMethod findMethod(ParsedMethod pm, Map<String, Long> classIdByName,
            Map<Long, List<JavaMethod>> methodsByClassId) {
        Long classId = classIdByName.get(pm.qualifiedClassName());
        if (classId == null) {
            return null;
        }
        List<JavaMethod> candidates = methodsByClassId.getOrDefault(classId, List.of()).stream()
                .filter(m -> m.getMethodName().equals(pm.methodName()))
                .toList();
        // Overload: ưu tiên method có khoảng dòng chứa dòng đầu tiên trong jacoco
        return candidates.stream()
                .filter(m -> m.getLineStart() != null && m.getLineEnd() != null
                        && pm.firstLine() >= m.getLineStart() && pm.firstLine() <= m.getLineEnd())
                .findFirst()
                .orElse(candidates.isEmpty() ? null : candidates.get(0));
    }

    private CoverageDetail toDetail(ParsedMethod pm, Long reportId, JavaMethod method) {
        if (method == null) {
            return null;
        }
        CoverageDetail detail = new CoverageDetail();
        detail.setReportId(reportId);
        detail.setMethodId(method.getId());
        detail.setLineCoverage(pm.lineCoverage());
        detail.setBranchCoverage(pm.branchCoverage());
        detail.setMissedLines(pm.missedLines());
        detail.setMissedBranches(pm.missedBranches());
        detail.setHasGap(pm.lineCoverage().compareTo(LINE_THRESHOLD) < 0
                || pm.branchCoverage().compareTo(BRANCH_THRESHOLD) < 0);
        return detail;
    }

    private CoverageReportDto toDto(CoverageReport report, List<CoverageDetail> reportDetails, Long projectId, ServiceScopeResolver.ServiceScope scope) {
        Map<Long, JavaClass> classById = classes.findByProjectId(projectId).stream().filter(javaClass->scope==null||scope.classIds().contains(javaClass.getId()))
                .collect(Collectors.toMap(JavaClass::getId, Function.identity()));
        List<Long> methodIds = reportDetails.stream().map(CoverageDetail::getMethodId).toList();
        Map<Long, JavaMethod> methodById = methodIds.isEmpty() ? Map.of()
                : methods.findAllById(methodIds).stream()
                        .collect(Collectors.toMap(JavaMethod::getId, Function.identity()));
        Set<Long> refinableMethodIds = plans.findByProjectId(projectId).stream()
                .filter(plan -> plan.getStatus() == ReviewStatus.APPROVED)
                .map(TestPlan::getBusinessRuleId)
                .map(rules::findById)
                .flatMap(Optional::stream)
                .filter(rule -> rule.getStatus() == ReviewStatus.APPROVED)
                .map(rule -> rule.getMethodId())
                .filter(methodId -> scope == null || (methodId != null && scope.methodIds().contains(methodId)))
                .collect(Collectors.toSet());
        // Vòng upload thứ mấy + số liệu vòng liền trước để hiển thị tiến bộ sau khi đóng gap
        List<CoverageReport> history = scope == null
                ? reports.findByProjectId(projectId) : reportsForScope(projectId, scope);
        int round = history.stream().map(CoverageReport::getId).toList().indexOf(report.getId()) + 1;
        CoverageReport previous = round > 1 ? history.get(round - 2) : null;
        Map<Long, LocalDateTime> supplementedAt = lastSupplementedAt(projectId);
        Map<Long, Map<Long, CoverageDetail>> detailsByReport = new HashMap<>();
        List<CoverageGapDto> gaps = reportDetails.stream()
                .filter(d -> Boolean.TRUE.equals(d.getHasGap()))
                .sorted(Comparator.comparing(CoverageDetail::getLineCoverage))
                .map(d -> toGap(d, beforeSupplement(d.getMethodId(), report, history, supplementedAt, detailsByReport),
                        methodById.get(d.getMethodId()), classById, refinableMethodIds))
                .toList();
        String resolvedServicePath = scope == null ? report.getServicePath() : scope.servicePath();
        return new CoverageReportDto(report.getId(), report.getProjectId(), resolvedServicePath, round <= 0 ? 1 : round,
                report.getLineCoverage(), report.getBranchCoverage(), report.getRequirementCoverage(),
                previous == null ? null : previous.getLineCoverage(),
                previous == null ? null : previous.getBranchCoverage(),
                previous == null ? null : previous.getRequirementCoverage(),
                report.getTotalLines(), report.getCoveredLines(), report.getTotalBranches(),
                report.getCoveredBranches(), report.getUploadedAt(), gaps,
                serviceCoverage(report, classById.values()), report.getTestsRun(), report.getTestsFailed());
    }

    /** Gắn số test của lượt chạy sandbox vào báo cáo coverage mà lượt đó tạo ra. */
    @Transactional
    public void recordTestRun(Long reportId, int tests, int failed) {
        reports.findById(reportId).ifPresent(report -> {
            report.setTestsRun(tests);
            report.setTestsFailed(failed);
            reports.save(report);
        });
    }

    /**
     * Xóa báo cáo đã được thay bằng lượt đo lại; chi tiết theo method xóa theo khóa ngoại.
     * ponytail: giữ lại file XML trên đĩa (vài chục KB); dọn khi thư mục coverage thật sự lớn.
     */
    @Transactional
    public void discard(Long reportId) {
        if (reports.existsById(reportId)) reports.deleteById(reportId);
    }

    /** Lúc tạo Test Case bổ sung coverage gần nhất của từng method (nhận biết qua dấu "JaCoCo round" trong traceSource). */
    private Map<Long, LocalDateTime> lastSupplementedAt(Long projectId) {
        Map<Long, Long> methodByPlan = new HashMap<>();
        Map<Long, LocalDateTime> result = new HashMap<>();
        for (var testCase : cases.findByProjectId(projectId)) {
            if (testCase.getCreatedAt() == null || testCase.getTraceSource() == null
                    || !testCase.getTraceSource().contains("JaCoCo")) continue;
            if (methodByPlan.isEmpty()) {
                plans.findByProjectId(projectId).forEach(plan -> rules.findById(plan.getBusinessRuleId())
                        .ifPresent(rule -> methodByPlan.put(plan.getId(), rule.getMethodId())));
            }
            Long methodId = methodByPlan.get(testCase.getTestPlanId());
            if (methodId != null) result.merge(methodId, testCase.getCreatedAt(), (a, b) -> a.isAfter(b) ? a : b);
        }
        return result;
    }

    /**
     * Số đo của method ngay trước lượt bổ sung gần nhất; null nếu chưa bổ sung hoặc report này chưa đo lại sau lượt đó.
     * Không lấy report liền trước: sandbox nạp coverage sau mỗi lần chạy (AI sửa test, tự "Tiếp tục sinh") nên report
     * liền trước thường cùng một lượt sinh, chưa phải bằng chứng rằng đã thử bổ sung mà không cải thiện.
     */
    private CoverageDetail beforeSupplement(Long methodId, CoverageReport report, List<CoverageReport> history,
            Map<Long, LocalDateTime> supplementedAt, Map<Long, Map<Long, CoverageDetail>> detailsByReport) {
        LocalDateTime supplemented = supplementedAt.get(methodId);
        if (supplemented == null || report.getUploadedAt() == null || report.getUploadedAt().isBefore(supplemented)) return null;
        return history.stream()
                .filter(past -> past.getUploadedAt() != null && past.getUploadedAt().isBefore(supplemented))
                .max(Comparator.comparing(CoverageReport::getUploadedAt))
                .map(past -> detailsByReport.computeIfAbsent(past.getId(), id -> details.findByReportId(id).stream()
                        .collect(Collectors.toMap(CoverageDetail::getMethodId, Function.identity(), (a, b) -> a))).get(methodId))
                .orElse(null);
    }

    /**
     * Gộp counter các class Service trong phạm vi: số tổng của report tính cả config,
     * controller, lớp main nên không phản ánh đúng phần GreyTest sinh test. Đọc lại XML đã
     * lưu để report cũ cũng có số liệu mà không cần đổi schema.
     */
    private ServiceCoverageDto serviceCoverage(CoverageReport report, Collection<JavaClass> scopedClasses) {
        if (report.getXmlFilePath() == null) {
            return null;
        }
        List<ParsedClass> parsedClasses;
        try {
            parsedClasses = parseStoredXml(Path.of(report.getXmlFilePath())).classes();
        } catch (StorageException | IllegalArgumentException e) {
            // Chỉ số phụ: file XML mất hoặc hỏng không được làm hỏng số liệu đã lưu trong DB
            log.warn("Bỏ qua Service coverage của report {}: {}", report.getId(), e.getMessage());
            return null;
        }
        Set<String> serviceClassNames = scopedClasses.stream()
                .filter(javaClass -> javaClass.getClassType() == ClassType.SERVICE)
                .map(JavaClass::getQualifiedName)
                .collect(Collectors.toSet());
        List<ParsedClass> serviceClasses = parsedClasses.stream()
                .filter(parsedClass -> serviceClassNames.contains(outerClassName(parsedClass.qualifiedName())))
                .toList();
        int totalLines = serviceClasses.stream().mapToInt(ParsedClass::totalLines).sum();
        if (totalLines == 0) {
            return null;
        }
        int coveredLines = serviceClasses.stream().mapToInt(ParsedClass::coveredLines).sum();
        int totalBranches = serviceClasses.stream().mapToInt(ParsedClass::totalBranches).sum();
        int coveredBranches = serviceClasses.stream().mapToInt(ParsedClass::coveredBranches).sum();
        return new ServiceCoverageDto(totalLines, coveredLines, totalBranches, coveredBranches,
                percent(coveredLines, totalLines),
                totalBranches == 0 ? null : percent(coveredBranches, totalBranches));
    }

    /** Class lồng/ẩn danh (Foo$Bar, Foo$1) thuộc về class ngoài cùng Foo. */
    private String outerClassName(String qualifiedName) {
        int nested = qualifiedName.indexOf('$');
        return nested < 0 ? qualifiedName : qualifiedName.substring(0, nested);
    }

    private CoverageGapDto toGap(CoverageDetail detail, CoverageDetail previousDetail, JavaMethod method,
            Map<Long, JavaClass> classById, Set<Long> refinableMethodIds) {
        JavaClass cls = method == null ? null : classById.get(method.getClassId());
        String className = cls == null ? "" : cls.getClassName();
        String methodName = method == null ? "" : method.getMethodName();
        String risk = detail.getLineCoverage().compareTo(HIGH_RISK_THRESHOLD) < 0 ? "HIGH" : "MEDIUM";
        boolean linkedService = cls != null && cls.getClassType() == ClassType.SERVICE
                && refinableMethodIds.contains(detail.getMethodId());
        boolean unchanged = linkedService && previousDetail != null
                && Objects.equals(detail.getMissedLines(), previousDetail.getMissedLines())
                && Objects.equals(detail.getMissedBranches(), previousDetail.getMissedBranches());
        boolean refinable = linkedService && !unchanged;
        String gapSuggestion = unchanged
                ? "Không thể cải thiện tự động sau vòng trước; cần kiểm tra nhánh không thể tiếp cận hoặc bổ sung test thủ công"
                : refinable
                ? suggestion(detail)
                : cls != null && cls.getClassType() == ClassType.SERVICE
                        ? "Chưa liên kết với Business Rule và Test Plan đã duyệt"
                        : "Ngoài phạm vi sinh Service Unit Test của GreyTest";
        return new CoverageGapDto(detail.getMethodId(), className, methodName,
                detail.getLineCoverage(), detail.getBranchCoverage(),
                detail.getMissedLines(), detail.getMissedBranches(), risk, gapSuggestion, refinable);
    }

    /** Gợi ý heuristic dựa trên phần bị miss (không gọi AI). */
    private String suggestion(CoverageDetail detail) {
        List<Integer> missedBranches = detail.getMissedBranches();
        List<Integer> missedLines = detail.getMissedLines();
        if (missedBranches != null && !missedBranches.isEmpty()) {
            return "Bổ sung test case cho các nhánh điều kiện chưa cover (dòng " + joinLines(missedBranches) + ")";
        }
        if (missedLines != null && !missedLines.isEmpty()) {
            return "Bổ sung test case cho các dòng chưa được thực thi (dòng " + joinLines(missedLines) + ")";
        }
        return "Bổ sung test case để tăng coverage cho method này";
    }

    private String joinLines(List<Integer> lines) {
        String joined = lines.stream().limit(5).map(String::valueOf).collect(Collectors.joining(", "));
        return lines.size() > 5 ? joined + ", ..." : joined;
    }

    private ParsedReport parseStoredXml(Path xmlPath) {
        try (InputStream in = Files.newInputStream(xmlPath)) {
            return parser.parse(in);
        } catch (IOException e) {
            throw new StorageException("Không đọc được file coverage XML đã lưu", e);
        }
    }

    private BigDecimal percent(int covered, int total) {
        if (total == 0) {
            return BigDecimal.valueOf(100).setScale(2, RoundingMode.HALF_UP);
        }
        return BigDecimal.valueOf(covered * 100.0 / total).setScale(2, RoundingMode.HALF_UP);
    }

    private Project ensure(Long id) {
        return projects.findById(id).orElseThrow(() -> new ProjectNotFoundException(id));
    }
}
