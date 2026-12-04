package com.greytest.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

import com.greytest.dto.agent.GenerationResponseDtos.GeneratedUnitTestDto;
import com.greytest.dto.agent.GenerationResponseDtos.UnitTestResponseDto;
import com.greytest.entity.Project;
import com.greytest.entity.TestCase;
import com.greytest.entity.TestPlan;
import com.greytest.entity.UnitTest;
import com.greytest.entity.enums.ProjectStatus;
import com.greytest.entity.enums.ReviewStatus;
import com.greytest.repository.ProjectRepository;
import com.greytest.repository.TestCaseRepository;
import com.greytest.repository.TestPlanRepository;
import com.greytest.repository.UnitTestRepository;
import com.greytest.service.agent.AIAgentService;
import com.greytest.service.agent.LlmResponseException;

@ExtendWith(MockitoExtension.class)
class UnitTestServiceTest {

    @Test
    void removesOnlyStoredTestsMatchedToAttributedCompilerErrorsAndLogsCaseAndReason() {
        var failures=repairFixture(3,false);
        var first=units.findByTestCaseId(1L);
        var second=units.findByTestCaseId(2L);
        var third=units.findByTestCaseId(3L);
        var logs=new java.util.ArrayList<String>();
        GenerationJobContext.bind(7L,logs::add);
        try {
            int removed=service.removeUncompilable(1L,List.of(failures.get(0),failures.get(0),
                    new UnitTestService.TestFailure("demo.Service2Test_Fixture2Test","case2","COMPILATION ERROR: missing stub",false),
                    new UnitTestService.TestFailure("demo.Service3Test","case3","NullPointerException",false),
                    new UnitTestService.TestFailure("demo.Service3Test","case3","COMPILATION ERROR: assertion",true),
                    new UnitTestService.TestFailure("demo.HandwrittenTest","case3","COMPILATION ERROR: bad stub",false)));
            assertThat(removed).isEqualTo(2);
        } finally { GenerationJobContext.clear(); }
        verify(units).delete(first);
        verify(units).delete(second);
        verify(units,never()).delete(third);
        assertThat(logs).containsExactly(
                "Đã loại Unit Test của TC-1 (ID 1): demo.Service1Test#case1. Lý do: COMPILATION ERROR: bad stub",
                "Đã loại Unit Test của TC-2 (ID 2): demo.Service2Test_Fixture2Test#case2. Lý do: COMPILATION ERROR: missing stub");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"repaired", "blocked", "failed"})
    void resumeRevalidatesStoredUnitsAndPreservesValidOnesAndEditedOracle(String outcome) {
        boolean blocked = outcome.equals("blocked"); boolean failed = outcome.equals("failed");
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.TEST_GENERATED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        var first = approvedCase(1L, 20L); var second = approvedCase(2L, 20L); second.setIsModified(true);
        second.setExpectedResult("Human approved expected value");
        var good = new UnitTest(); good.setTestCaseId(1L); good.setSourceCode(validSource("ServiceTest", "case1"));
        var bad = new UnitTest(); bad.setTestCaseId(2L); bad.setSourceCode("old invalid fixture");
        Map<Long, UnitTest> stored = new java.util.HashMap<>(); stored.put(1L, good); stored.put(2L, bad);
        when(projects.findById(1L)).thenReturn(Optional.of(project)); when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(first, second)); when(plans.findById(20L)).thenReturn(Optional.of(plan));
        if (!blocked && !failed) when(cases.findById(2L)).thenReturn(Optional.of(second));
        when(units.findByTestCaseId(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call -> stored.get(call.<Long>getArgument(0)));
        var upstreamReads = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(call -> {
            com.greytest.service.agent.GenerationContextBuilder.inputSnapshot("approved-upstream", upstreamReads::incrementAndGet);
            if (call.getArgument(1) == bad) throw new LlmResponseException("Missing collection stub");
            return null;
        }).when(ai).validateExistingUnitTest(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.any(UnitTest.class), org.mockito.ArgumentMatchers.isNull());
        var output = blocked ? new UnitTestResponseDto(List.of(), List.of(new com.greytest.dto.agent.GenerationResponseDtos.BlockedUnitTestDto(2L, "TC-2", "not feasible")))
                : new UnitTestResponseDto(List.of(generated(2L, validSource("ServiceTest", "case2"))));
        if (failed) when(ai.generateUnitTests(1L, Set.of(2L))).thenThrow(new LlmResponseException("provider failed"));
        else when(ai.generateUnitTests(1L, Set.of(2L))).thenReturn(output);
        if (!blocked && !failed) when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(call -> {
            List<UnitTest> saved = call.getArgument(0); saved.forEach(unit -> stored.put(unit.getTestCaseId(), unit)); return saved;
        });
        if (failed) assertThatThrownBy(() -> service.generate(1L, (String) null, true)).hasMessageContaining("provider failed");
        else service.generate(1L, (String) null, true);
        if (failed) verify(generationProgress).failStep(1L, com.greytest.dto.GenerationProgressStage.UNIT_TEST, 0, "provider failed");
        verify(ai).validateExistingUnitTest(1L, good, null);
        assertThat(upstreamReads.get()).isEqualTo(1);
        verify(ai).generateUnitTests(1L, Set.of(2L));
        verify(ai, never()).generateUnitTests(1L, Set.of(1L, 2L));
        assertThat(stored.get(1L)).isSameAs(good);
        assertThat(second.getIsModified()).isTrue(); assertThat(second.getExpectedResult()).isEqualTo("Human approved expected value");
        if (blocked || failed) {
            assertThat(project.getStatus()).isEqualTo(ProjectStatus.CASE_APPROVED);
            verify(generationProgress, never()).completeAfterCommit(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = ProjectStatus.class, names = {"CASE_APPROVED", "TEST_GENERATED"})
    void keepsValidTestsAndRecoversOnlyMissingNonBlockedCases(ProjectStatus initialStatus) {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(initialStatus);
        TestPlan plan = new TestPlan();
        plan.setId(20L);
        plan.setProjectId(1L);
        plan.setBusinessRuleId(10L);
        plan.setStatus(ReviewStatus.APPROVED);
        List<TestCase> approved = List.of(approvedCase(1L, 20L), approvedCase(2L, 20L), approvedCase(3L, 20L));
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(cases.findById(1L)).thenReturn(Optional.of(approved.get(0)));
        when(cases.findById(3L)).thenReturn(Optional.of(approved.get(2)));
        when(ai.generateUnitTests(1L, Set.of(1L, 2L, 3L))).thenReturn(new UnitTestResponseDto(
                List.of(generated(1L, validSource("ServiceTest", "case1"))),
                List.of(new com.greytest.dto.agent.GenerationResponseDtos.BlockedUnitTestDto(2L, "TC-002", "Math.random branch cannot be controlled"))));
        when(ai.generateUnitTests(1L, Set.of(3L))).thenReturn(new UnitTestResponseDto(
                List.of(generated(3L, validSource("ServiceTest", "case3")))));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        var result = org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> service.generate(1L));

        assertThat(result).extracting("testCaseId").containsExactly(1L, 3L);
        verify(ai).validateUnitTestPrerequisites(1L, Set.of(1L, 2L, 3L));
        verify(ai, org.mockito.Mockito.times(2)).generateUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anySet());
        assertThat(project.getStatus()).isEqualTo(ProjectStatus.CASE_APPROVED);
        verify(generationProgress).partialAfterCommit(org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(com.greytest.dto.GenerationProgressStage.UNIT_TEST),
                org.mockito.ArgumentMatchers.contains("TC-002"));
        verify(generationProgress, never()).completeAfterCommit(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void allBlockedSupplementalCasesFinishPartialWithoutRetryOrProjectPromotion() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setId(20L);
        plan.setProjectId(1L);
        plan.setBusinessRuleId(10L);
        plan.setStatus(ReviewStatus.APPROVED);
        TestCase blocked = approvedCase(31L, 20L);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findById(31L)).thenReturn(Optional.of(blocked));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(1L, Set.of(31L))).thenReturn(new UnitTestResponseDto(List.of(),
                List.of(new com.greytest.dto.agent.GenerationResponseDtos.BlockedUnitTestDto(31L, "TC-031", "Uncontrollable random branch"))));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        assertThat(org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> service.generateSupplemental(1L, List.of(31L)))).isEmpty();

        verify(ai).generateUnitTests(1L, Set.of(31L));
        verify(ai).validateUnitTestPrerequisites(1L, Set.of(31L));
        verify(projects, never()).save(org.mockito.ArgumentMatchers.any());
        verify(generationProgress).partialAfterCommit(org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(com.greytest.dto.GenerationProgressStage.UNIT_TEST), org.mockito.ArgumentMatchers.contains("TC-031"));
    }

    @Test
    void continuesWithIndependentBatchesWhenAnEntireBatchIsBlocked() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setId(20L);
        plan.setProjectId(1L);
        plan.setBusinessRuleId(10L);
        plan.setStatus(ReviewStatus.APPROVED);
        List<TestCase> approved = LongStream.rangeClosed(1, 5).mapToObj(id -> approvedCase(id, 20L)).toList();
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(cases.findById(5L)).thenReturn(Optional.of(approved.get(4)));
        when(ai.generateUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anySet()))
                .thenAnswer(invocation -> {
                    Set<Long> ids = invocation.getArgument(1);
                    if(ids.contains(1L)) return new UnitTestResponseDto(List.of(), ids.stream()
                            .map(id -> new com.greytest.dto.agent.GenerationResponseDtos.BlockedUnitTestDto(id, "TC-" + id, "Uncontrollable random branch"))
                            .toList());
                    return new UnitTestResponseDto(List.of(generated(5L, validSource("ServiceTest", "case5"))));
                });
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        assertThat(service.generate(1L)).singleElement().extracting("testCaseId").isEqualTo(5L);

        verify(ai).validateUnitTestPrerequisites(1L, LongStream.rangeClosed(1, 5).boxed().collect(java.util.stream.Collectors.toSet()));
        verify(ai, org.mockito.Mockito.times(2)).generateUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anySet());
        verify(generationProgress).partialAfterCommit(org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(com.greytest.dto.GenerationProgressStage.UNIT_TEST), org.mockito.ArgumentMatchers.contains("4 Test Case"));
        assertThat(project.getStatus()).isEqualTo(ProjectStatus.CASE_APPROVED);
    }

    @Mock private UnitTestRepository units;
    @Mock private TestCaseRepository cases;
    @Mock private TestPlanRepository plans;
    @Mock private ProjectRepository projects;
    @Mock private AIAgentService ai;
    @Mock private UnitTestFileService files;
    @Mock private PlatformTransactionManager transactionManager;
    @Mock private GenerationProgressService generationProgress;
    @InjectMocks private UnitTestService service;

    @Test
    void scopedPendingCaseIsRejectedBeforeDeletingExistingUnitTests() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_PENDING_REVIEW);
        var resolver = org.mockito.Mockito.mock(ServiceScopeResolver.class);
        var artifacts = org.mockito.Mockito.mock(ServicePipelineStatusService.class);
        var scope = new ServiceScopeResolver.ServiceScope("service-a", Set.of(), Set.of(11L));
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(resolver.resolve(1L, "service-a")).thenReturn(scope);
        TestPlan plan = new TestPlan();
        plan.setId(20L);
        plan.setProjectId(1L);
        plan.setStatus(ReviewStatus.APPROVED);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        TestCase pending = approvedCase(31L, 20L);
        pending.setStatus(ReviewStatus.PENDING_REVIEW);
        when(artifacts.cases(1L, scope)).thenReturn(List.of(pending));
        var scopedService = new UnitTestService(units, cases, plans, projects, ai, files,
                transactionManager, generationProgress, resolver, artifacts);

        assertThatThrownBy(() -> scopedService.generate(1L, "service-a"))
                .isInstanceOf(LlmResponseException.class);
        org.mockito.Mockito.verifyNoInteractions(ai, units);
    }

    @Test
    void pendingCaseIsRejectedBeforeDeletingExistingUnitTestsOrCallingAi() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setId(20L);
        plan.setProjectId(1L);
        plan.setStatus(ReviewStatus.APPROVED);
        TestCase pending = new TestCase();
        pending.setId(31L);
        pending.setTestPlanId(20L);
        pending.setStatus(ReviewStatus.PENDING_REVIEW);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(pending));

        assertThatThrownBy(() -> service.generate(1L)).isInstanceOf(LlmResponseException.class)
                .hasMessageContaining("approve");
        org.mockito.Mockito.verifyNoInteractions(ai, units);
        assertThat(pending.getStatus()).isEqualTo(ReviewStatus.PENDING_REVIEW);
    }

    @Test
    void refinementGeneratesOnlyNewCasesAndPreservesOldUnitTests() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        TestCase testCase = new TestCase();
        testCase.setId(31L);
        testCase.setTestPlanId(20L);
        testCase.setCaseCode("TC-031");
        testCase.setTraceSource("BR-007 [IF-1-FALSE] -> TP-020");
        testCase.setStatus(ReviewStatus.APPROVED);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findById(31L)).thenReturn(Optional.of(testCase));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(1L, java.util.Set.of(31L))).thenReturn(new UnitTestResponseDto(List.of(
                new GeneratedUnitTestDto(31L, "OrderServiceTest", "createOrder_missingBranch",
                        "demo", "NEW_TEST", "package demo; class OrderServiceTest { @org.junit.jupiter.api.Test void createOrder_missingBranch(){} }"))));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList()))
                .thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.generateSupplemental(1L, List.of(31L));

        assertThat(result).singleElement()
                .satisfies(test -> {
                    assertThat(test.generationType()).isEqualTo("SUPPLEMENT_EXISTING_TEST");
                    assertThat(test.sourceCode()).startsWith(
                            "// GreyTest trace: TC-031 | BR-007 [IF-1-FALSE] -> TP-020");
                });
        verify(units, never()).deleteAll();
        verify(projects).save(project);
        verify(generationProgress).completeAfterCommit(
                org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(com.greytest.dto.GenerationProgressStage.UNIT_TEST),
                org.mockito.ArgumentMatchers.contains("Unit Test bổ sung"));
    }

    @Test
    void retriesWhenGeneratedTestUsesUninitializedFixture() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        TestCase testCase = approvedCase(31L, 20L);

        GeneratedUnitTestDto invalid = new GeneratedUnitTestDto(
                31L, "ServiceTest", "case31", "demo", "NEW_TEST",
                "package demo; class ServiceTest { private Object fixture; private static Object staticFixture; private Object nullFixture = null; private Object ctorFixture; private Object ctorLocalFixture; private Object loopFixture; void case31(Object value) { fixture = new Object(); } ServiceTest(Object ctorFixture) { ctorFixture = new Object(); } ServiceTest() { Object ctorLocalFixture = new Object(); ctorLocalFixture = new Object(); } "
                        + "@org.junit.jupiter.api.Test void case31() { fixture.toString(); staticFixture.toString(); nullFixture.toString(); ctorFixture.toString(); ctorLocalFixture.toString(); for (Object loopFixture : new Object[0]) { loopFixture.toString(); } loopFixture.toString(); } "
                        + "@org.junit.jupiter.api.BeforeEach void initializeLater() { Runnable init = () -> fixture = new Object(); } }");

        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        TestCase pendingSibling = approvedCase(32L, 20L);
        pendingSibling.setStatus(ReviewStatus.PENDING_REVIEW);
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(testCase, pendingSibling));
        when(cases.findById(31L)).thenReturn(Optional.of(testCase));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(1L, Set.of(31L)))
                .thenReturn(new UnitTestResponseDto(List.of(invalid)))
                .thenReturn(new UnitTestResponseDto(List.of(
                        new GeneratedUnitTestDto(31L, "ServiceTest", "case31",
                                "demo", "NEW_TEST", validSource("ServiceTest", "case31")))));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList()))
                .thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.generate(1L);

        assertThat(result).singleElement().extracting("testMethodName").isEqualTo("case31");
        verify(ai, org.mockito.Mockito.times(2)).generateUnitTests(1L, Set.of(31L));
        verify(units).saveAll(org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void generationBatchesApprovedCasesToKeepLlmRequestsBounded() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        List<TestCase> approved = LongStream.rangeClosed(1, 11).mapToObj(id -> {
            TestCase testCase = new TestCase();
            testCase.setId(id);
            testCase.setTestPlanId(20L);
            testCase.setStatus(ReviewStatus.APPROVED);
            org.mockito.Mockito.lenient().when(cases.findById(id)).thenReturn(Optional.of(testCase));
            return testCase;
        }).toList();
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.<Set<Long>>any()))
                .thenAnswer(invocation -> {
                    Set<Long> ids = invocation.getArgument(1);
                    return new UnitTestResponseDto(ids.stream()
                            .map(id -> new GeneratedUnitTestDto(id, "ServiceTest", "case" + id,
                                    "demo", "NEW_TEST", validSource("ServiceTest", "case" + id)))
                            .toList());
                });
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.generate(1L);

        assertThat(result).hasSize(11);
        ArgumentCaptor<Set<Long>> batches = ArgumentCaptor.forClass(Set.class);
        verify(ai, org.mockito.Mockito.times(3)).generateUnitTests(
                org.mockito.ArgumentMatchers.eq(1L), batches.capture());
        assertThat(batches.getAllValues()).extracting(Set::size).containsExactly(4, 4, 3);
        verify(generationProgress).completeAfterCommit(
                org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(com.greytest.dto.GenerationProgressStage.UNIT_TEST),
                org.mockito.ArgumentMatchers.contains("Unit Test"));
    }

    @Test
    void generationSplitsAndRetriesOnlyMissingOrMalformedUnitTests() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        List<TestCase> approved = LongStream.rangeClosed(1, 4).mapToObj(id -> {
            TestCase testCase = new TestCase();
            testCase.setId(id);
            testCase.setTestPlanId(20L);
            testCase.setStatus(ReviewStatus.APPROVED);
            when(cases.findById(id)).thenReturn(Optional.of(testCase));
            return testCase;
        }).toList();
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.<Set<Long>>any()))
                .thenAnswer(invocation -> {
                    Set<Long> ids = invocation.getArgument(1);
                    if (ids.size() == 4) {
                        return new UnitTestResponseDto(List.of(
                                generated(1L, validSource("ServiceTest", "case1")),
                                generated(2L, "package demo; class ServiceTest { void broken(")));
                    }
                    return new UnitTestResponseDto(ids.stream()
                            .map(id -> generated(id, validSource("ServiceTest", "case" + id)))
                            .toList());
                });
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.generate(1L);

        assertThat(result).extracting("testCaseId").containsExactlyInAnyOrder(1L, 2L, 3L, 4L);
        ArgumentCaptor<Set<Long>> requests = ArgumentCaptor.forClass(Set.class);
        verify(ai, org.mockito.Mockito.times(3)).generateUnitTests(
                org.mockito.ArgumentMatchers.eq(1L), requests.capture());
        assertThat(requests.getAllValues()).containsExactly(
                Set.of(1L, 2L, 3L, 4L), Set.of(2L), Set.of(3L, 4L));
        verify(generationProgress).log(
                org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(com.greytest.dto.GenerationProgressStage.UNIT_TEST),
                org.mockito.ArgumentMatchers.contains("[2, 3, 4]"));
    }

    @Test
    void generationRejectsParseableJavaWithoutDeclaredTestMethod() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        TestCase testCase = new TestCase();
        testCase.setId(31L);
        testCase.setTestPlanId(20L);
        testCase.setStatus(ReviewStatus.APPROVED);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(cases.findById(31L)).thenReturn(Optional.of(testCase));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(1L, Set.of(31L))).thenReturn(new UnitTestResponseDto(List.of(
                generated(31L, "package demo; class ServiceTest {}"))));

        assertThatThrownBy(() -> service.generateSupplemental(1L, List.of(31L)))
                .isInstanceOf(LlmResponseException.class)
                .hasMessageContaining("31");
        verify(units, never()).saveAll(org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void generationAcceptsJava21SourceSyntax() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        TestCase testCase = new TestCase();
        testCase.setId(31L);
        testCase.setTestPlanId(20L);
        testCase.setStatus(ReviewStatus.APPROVED);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findById(31L)).thenReturn(Optional.of(testCase));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(1L, Set.of(31L))).thenReturn(new UnitTestResponseDto(List.of(
                generated(31L, "package demo; record Fixture(String value) {} "
                        + "class ServiceTest { @org.junit.jupiter.api.Test void case31(){ "
                        + "Object value = new Fixture(\"ok\"); String result = switch(value) { "
                        + "case Fixture(String text) when !text.isBlank() -> text; default -> \"\"; }; } }"))));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.generateSupplemental(1L, List.of(31L));

        assertThat(result).singleElement().satisfies(test ->
                assertThat(test.sourceCode()).contains("case Fixture(String text) when"));
        verify(ai).generateUnitTests(1L, Set.of(31L));
    }

    @Test
    void generationStoresApprovedEqualityAssertionWithoutExecutingProduction() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        TestCase testCase = new TestCase();
        testCase.setId(31L);
        testCase.setTestPlanId(20L);
        testCase.setStatus(ReviewStatus.APPROVED);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findById(31L)).thenReturn(Optional.of(testCase));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        testCase.setExpectedResult("Transfer succeeds when balance equals amount");
        testCase.setTestData(Map.of("balance", 100, "amount", 100));
        when(ai.generateUnitTests(1L, Set.of(31L))).thenReturn(new UnitTestResponseDto(List.of(
                generated(31L, "package demo; class ServiceTest { "
                        + "@org.junit.jupiter.api.Test void case31(){ "
                        + "TransferService service = new TransferService(); "
                        + "org.junit.jupiter.api.Assertions.assertTrue(service.transfer(100, 100)); } }"))));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.generateSupplemental(1L, List.of(31L));

        assertThat(result).singleElement().satisfies(test ->
                assertThat(test.sourceCode()).contains("assertTrue(service.transfer(100, 100))"));
        verify(ai).generateUnitTests(1L, Set.of(31L));
    }

    @Test
    void generationRetriesInitialSingleCaseOnce() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        TestCase testCase = new TestCase();
        testCase.setId(31L);
        testCase.setTestPlanId(20L);
        testCase.setStatus(ReviewStatus.APPROVED);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findById(31L)).thenReturn(Optional.of(testCase));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(1L, Set.of(31L)))
                .thenReturn(new UnitTestResponseDto(List.of(
                                generated(31L, "package demo; class ServiceTest { void broken("))),
                        new UnitTestResponseDto(List.of(
                                generated(31L, validSource("ServiceTest", "case31")))));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.generateSupplemental(1L, List.of(31L));

        assertThat(result).hasSize(1);
        verify(ai, org.mockito.Mockito.times(2)).generateUnitTests(1L, Set.of(31L));
        verify(generationProgress).log(
                org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(com.greytest.dto.GenerationProgressStage.UNIT_TEST),
                org.mockito.ArgumentMatchers.contains("[31]"));
    }

    @Test
    void keepsPassingTestsWhenRecoveryCallBudgetIsExhausted() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        List<TestCase> approved = LongStream.rangeClosed(1, 4).mapToObj(id -> {
            TestCase testCase = new TestCase();
            testCase.setId(id);
            testCase.setTestPlanId(20L);
            testCase.setStatus(ReviewStatus.APPROVED);
            org.mockito.Mockito.lenient().when(cases.findById(id)).thenReturn(Optional.of(testCase));
            return testCase;
        }).toList();
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.<Set<Long>>any()))
                .thenAnswer(invocation -> {
                    Set<Long> ids = invocation.getArgument(1);
                    if (ids.equals(Set.of(1L)) || ids.equals(Set.of(2L))) {
                        return new UnitTestResponseDto(ids.stream()
                                .map(id -> generated(id, validSource("ServiceTest", "case" + id)))
                                .toList());
                    }
                    return new UnitTestResponseDto(List.of());
                });
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.generate(1L);

        // Case 3 và 4 hết lượt phục hồi nhưng không được làm mất test đã đạt của case 1 và 2.
        assertThat(result).extracting("testCaseId").containsExactly(1L, 2L);
        verify(ai, org.mockito.Mockito.times(5)).generateUnitTests(
                org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.<Set<Long>>any());
        verify(ai).recordCaseFailure(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(3L), org.mockito.ArgumentMatchers.any());
        verify(ai).recordCaseFailure(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(4L), org.mockito.ArgumentMatchers.any());
        verify(generationProgress).partialAfterCommit(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.contains("Còn 2 Test Case chưa sinh được"));
        assertThat(project.getStatus()).isEqualTo(ProjectStatus.CASE_APPROVED);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1})
    void unfinishedCasesAreResumedOnlyWhenExplicitlyEnabled(int rounds) {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "autoResumeRounds", rounds);
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        List<TestCase> approved = List.of(approvedCase(1L, 20L), approvedCase(2L, 20L));
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(cases.findById(1L)).thenReturn(Optional.of(approved.get(0)));
        when(cases.findById(2L)).thenReturn(Optional.of(approved.get(1)));
        var first =new UnitTestResponseDto(List.of(generated(1L, validSource("ServiceTest", "case1"))));
        var second = new UnitTestResponseDto(List.of(generated(2L, validSource("ServiceTest", "case2"))));
        when(ai.generateUnitTests(1L, Set.of(1L, 2L))).thenReturn(first);
        // Lượt phục hồi trong batch vẫn hỏng; lượt tự tiếp tục sinh mới đạt.
        when(ai.generateUnitTests(1L, Set.of(2L))).thenReturn(new UnitTestResponseDto(List.of()), second);
        Map<Long, UnitTest> stored = new java.util.HashMap<>();
        when(units.findByTestCaseId(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call -> stored.get(call.<Long>getArgument(0)));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(call -> {
            List<UnitTest> saved = call.getArgument(0); saved.forEach(unit -> stored.put(unit.getTestCaseId(), unit)); return saved;
        });

        assertThat(service.generate(1L)).extracting("testCaseId")
                .containsExactlyInAnyOrder(rounds == 0 ? new Long[]{1L} : new Long[]{1L, 2L});

        assertThat(project.getStatus()).isEqualTo(rounds == 0 ? ProjectStatus.CASE_APPROVED : ProjectStatus.TEST_GENERATED);
        verify(ai, org.mockito.Mockito.times(1)).generateUnitTests(1L, Set.of(1L, 2L));
        verify(ai, org.mockito.Mockito.times(rounds == 0 ? 1 : 2)).generateUnitTests(1L, Set.of(2L));
        verify(generationProgress, org.mockito.Mockito.times(rounds == 0 ? 1 : 0))
                .partialAfterCommit(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "java.lang.NullPointerException at Service.java:105",
            "COMPILATION ERROR: unreported exception jakarta.mail.MessagingException; must be caught or declared to be thrown",
            "COMPILATION ERROR: unreported exception java.io.IOException; must be caught or declared to be thrown"})
    void aTestThatFailsWhenReallyRunIsRepairedByAiUsingTheRealFailure(String diagnostic) {
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.TEST_GENERATED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        TestCase approved = approvedCase(1L, 20L);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(approved));
        when(cases.findById(1L)).thenReturn(Optional.of(approved));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        UnitTest old = new UnitTest(); old.setTestCaseId(1L); old.setPackageName("demo"); old.setTestClassName("ServiceTest");
        old.setTestMethodName("case1"); old.setSourceCode(validSource("ServiceTest", "case1"));
        Map<Long, UnitTest> stored = new java.util.HashMap<>(Map.of(1L, old));
        when(units.findByTestCaseId(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call -> stored.get(call.<Long>getArgument(0)));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(call -> {
            List<UnitTest> saved = call.getArgument(0); saved.forEach(unit -> stored.put(unit.getTestCaseId(), unit)); return saved;
        });
        when(ai.repairUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(Set.of(1L)),
                org.mockito.ArgumentMatchers.contains(diagnostic)))
                .thenReturn(new UnitTestResponseDto(List.of(generated(1L,
                        validSource("ServiceTest", "case1").replace("case1()", "case1() throws Exception") + " // fixed"))));

        List<UnitTest> replaced = service.repairFailing(1L, List.of(
                new UnitTestService.TestFailure("demo.ServiceTest", "case1", diagnostic, false),
                // Test không do GreyTest sinh (không khớp Unit Test nào) thì bỏ qua, không gọi AI.
                new UnitTestService.TestFailure("demo.HandWrittenTest", "other", "boom", false)));

        assertThat(replaced).singleElement().satisfies(previous -> {
            assertThat(previous.getTestCaseId()).isEqualTo(1L);
            assertThat(previous.getSourceCode()).doesNotContain("// fixed");
        });
        assertThat(stored.get(1L).getSourceCode()).contains("throws Exception", "// fixed");
        verify(ai, org.mockito.Mockito.times(1)).repairUnitTests(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @org.junit.jupiter.api.Test
    void unusedMockitoStubsReportedByTheRealRunAreRemovedLocallyWithoutCallingAi() {
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.TEST_GENERATED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        TestCase approved = approvedCase(1L, 20L);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(approved));
        when(cases.findById(1L)).thenReturn(Optional.of(approved));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        UnitTest old = new UnitTest(); old.setTestCaseId(1L); old.setPackageName("demo"); old.setTestClassName("ServiceTest");
        old.setTestMethodName("case1"); old.setGenerationType("NEW_TEST");
        old.setSourceCode("package demo; class ServiceTest { java.util.List<String> repo;\n"
                + "  @org.junit.jupiter.api.Test void case1(){\n    org.mockito.Mockito.when(repo.get(0)).thenReturn(\"x\");\n"
                + "    org.junit.jupiter.api.Assertions.assertTrue(true);\n  }\n}");
        Map<Long, UnitTest> stored = new java.util.HashMap<>(Map.of(1L, old));
        when(units.findByTestCaseId(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call -> stored.get(call.<Long>getArgument(0)));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(call -> {
            List<UnitTest> saved = call.getArgument(0); saved.forEach(unit -> stored.put(unit.getTestCaseId(), unit)); return saved;
        });
        String detail = "org.mockito.exceptions.misusing.UnnecessaryStubbingException: \n"
                + com.greytest.service.coverage.SandboxTestRunService.UNUSED_STUB_LINE + "org.mockito.Mockito.when(repo.get(0)).thenReturn(\"x\");\n";

        List<UnitTest> replaced = service.repairFailing(1L, List.of(new UnitTestService.TestFailure("demo.ServiceTest", "case1", detail, false)));

        assertThat(replaced).singleElement().satisfies(previous -> assertThat(previous.getSourceCode()).contains("thenReturn"));
        assertThat(stored.get(1L).getSourceCode()).doesNotContain("thenReturn").contains("assertTrue(true)");
        verify(ai, never()).repairUnitTests(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        // Bản bỏ stub không qua kiểm tra ngữ nghĩa thì vẫn nhờ AI sửa, không lưu bản local.
        stored.put(1L, old);
        org.mockito.Mockito.doThrow(new LlmResponseException("needs the stub")).when(ai)
                .validateExistingUnitTest(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        when(ai.repairUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new UnitTestResponseDto(List.of()));
        assertThat(service.repairFailing(1L, List.of(new UnitTestService.TestFailure("demo.ServiceTest", "case1", detail, false)))).isEmpty();
        assertThat(stored.get(1L).getSourceCode()).contains("thenReturn");
        verify(ai).repairUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @org.junit.jupiter.api.Test
    void aCaseTheAiDeclinesIsBlockedAloneWhileTheRestOfTheBatchIsStillGenerated() {
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        List<TestCase> approved = List.of(approvedCase(1L, 20L), approvedCase(2L, 20L));
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(cases.findById(1L)).thenReturn(Optional.of(approved.get(0)));
        when(cases.findById(2L)).thenReturn(Optional.of(approved.get(1)));
        // AI báo thiếu source cho case 1; trước đây lỗi này làm cả lượt sinh dừng giữa chừng.
        when(ai.generateUnitTests(1L, Set.of(1L, 2L))).thenThrow(
                new com.greytest.service.agent.GenerationResponseParser.UnitTestGenerationError(1L, "MISSING_SOURCE", "TC-1: static context"));
        when(ai.generateUnitTests(1L, Set.of(2L))).thenReturn(new UnitTestResponseDto(List.of(generated(2L, validSource("ServiceTest", "case2")))));
        Map<Long, UnitTest> stored = new java.util.HashMap<>();
        when(units.findByTestCaseId(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call -> stored.get(call.<Long>getArgument(0)));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(call -> {
            List<UnitTest> saved = call.getArgument(0); saved.forEach(unit -> stored.put(unit.getTestCaseId(), unit)); return saved;
        });

        assertThat(service.generate(1L)).extracting("testCaseId").containsExactly(2L);

        verify(generationProgress).partialAfterCommit(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.contains("Còn 1 Test Case bị chặn"));
        verify(generationProgress, never()).fail(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void remembersOnlyTerminalDeclinesAndOnlyForTheCurrentJob(boolean terminal) {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "isolateBatchFailures", true);
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        var approved = approvedCase(1L, 20L);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(approved));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(cases.findById(1L)).thenReturn(Optional.of(approved));
        LlmResponseException failure = terminal
                ? new com.greytest.service.agent.GenerationResponseParser.UnitTestGenerationError(
                        1L, "UNSUPPORTED_BEHAVIOR", "Client is created internally; no injectable seam")
                : new LlmResponseException("Provider temporarily unavailable");
        when(ai.generateUnitTests(1L, Set.of(1L))).thenThrow(failure);
        GenerationJobContext.bind(7L, ignored -> {});
        try {
            service.generate(1L);
            service.generate(1L, (String) null, true);
            verify(ai, org.mockito.Mockito.times(terminal ? 1 : 2)).generateUnitTests(1L, Set.of(1L));
        } finally { GenerationJobContext.clear(); }
        GenerationJobContext.bind(7L, ignored -> {});
        try { service.generate(1L, (String) null, true); }
        finally { GenerationJobContext.clear(); }
        verify(ai, org.mockito.Mockito.times(terminal ? 2 : 3)).generateUnitTests(1L, Set.of(1L));
    }

    @org.junit.jupiter.api.Test
    void resumeStopsRegeneratingACaseThatFailedWithTheSameOutputErrorTwice() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "isolateBatchFailures", true);
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        var approved = approvedCase(1L, 20L);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(approved));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(cases.findById(1L)).thenReturn(Optional.of(approved));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        when(ai.generateUnitTests(1L, Set.of(1L))).thenAnswer(call -> {
            calls.incrementAndGet();
            throw new LlmResponseException("Unit Test semantic validation failed: same deterministic rejection",
                    LlmResponseException.ErrorClassification.LLM_OUTPUT_INVALID);
        });

        service.generate(1L);
        service.generate(1L, (String) null, true);
        int afterTwoIdenticalFailures = calls.get();
        service.generate(1L, (String) null, true);

        // Lượt thứ ba không gọi AI cho case đã hỏng y hệt hai lần; báo là bị chặn để người dùng xem lại.
        assertThat(calls.get()).isEqualTo(afterTwoIdenticalFailures);
        verify(generationProgress, org.mockito.Mockito.atLeastOnce()).partialAfterCommit(org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.contains("Test Case bị chặn"));
    }

    @org.junit.jupiter.api.Test
    void aBatchWhoseAiOutputStaysInvalidDoesNotStopTheWholeGeneration() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "isolateBatchFailures", true);
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        List<TestCase> approved = List.of(approvedCase(1L, 20L), approvedCase(2L, 20L));
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(cases.findById(1L)).thenReturn(Optional.of(approved.get(0)));
        when(cases.findById(2L)).thenReturn(Optional.of(approved.get(1)));
        when(ai.generateUnitTests(1L, Set.of(1L, 2L))).thenThrow(new LlmResponseException("Batch AI đã hết ngân sách gọi AI."));

        // Trước đây lỗi này ném ra ngoài và cả lượt sinh báo thất bại giữa chừng.
        service.generate(1L);

        verify(generationProgress).failStep(1L, com.greytest.dto.GenerationProgressStage.UNIT_TEST, 0, "Batch AI đã hết ngân sách gọi AI.");
        verify(generationProgress, never()).advanceStep(org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(com.greytest.dto.GenerationProgressStage.UNIT_TEST),
                org.mockito.ArgumentMatchers.eq(0), org.mockito.ArgumentMatchers.any());
        verify(generationProgress).partialAfterCommit(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.contains("Còn 2 Test Case chưa sinh được"));
        verify(generationProgress, never()).fail(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }
    @org.junit.jupiter.api.Test
    void truncatedOutputSplitsTheBatchInsteadOfResendingIt() {
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        List<TestCase> approved = List.of(approvedCase(1L, 20L), approvedCase(2L, 20L));
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(cases.findById(1L)).thenReturn(Optional.of(approved.get(0)));
        when(cases.findById(2L)).thenReturn(Optional.of(approved.get(1)));
        when(ai.generateUnitTests(1L, Set.of(1L, 2L))).thenThrow(new LlmResponseException.OutputTruncated("cut"));
        when(ai.generateUnitTests(1L, Set.of(1L))).thenReturn(new UnitTestResponseDto(List.of(generated(1L, validSource("ServiceTest", "case1")))));
        when(ai.generateUnitTests(1L, Set.of(2L))).thenReturn(new UnitTestResponseDto(List.of(generated(2L, validSource("ServiceTest", "case2")))));
        Map<Long, UnitTest> stored = new java.util.HashMap<>();
        when(units.findByTestCaseId(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call -> stored.get(call.<Long>getArgument(0)));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(call -> {
            List<UnitTest> saved = call.getArgument(0); saved.forEach(unit -> stored.put(unit.getTestCaseId(), unit)); return saved;
        });

        assertThat(service.generate(1L)).extracting("testCaseId").containsExactlyInAnyOrder(1L, 2L);

        verify(ai, org.mockito.Mockito.times(1)).generateUnitTests(1L, Set.of(1L, 2L));
        assertThat(project.getStatus()).isEqualTo(ProjectStatus.TEST_GENERATED);
    }

    @org.junit.jupiter.api.Test
    void regenerationKeepsOldUnitTestsUntilANewResultExists() {
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.TEST_GENERATED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        TestCase testCase = approvedCase(1L, 20L);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(testCase));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(1L, Set.of(1L))).thenThrow(new LlmResponseException("provider failed"));

        assertThatThrownBy(() -> service.generate(1L)).hasMessageContaining("provider failed");

        verify(units, never()).delete(org.mockito.ArgumentMatchers.any());
        verify(generationProgress).fail(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.contains("giữ Unit Test cũ"));
    }

    @org.junit.jupiter.api.Test
    void providerOutageDuringRecoveryIsNotReportedAsBlockedCase() {
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        List<TestCase> approved = List.of(approvedCase(1L, 20L), approvedCase(2L, 20L));
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(cases.findById(1L)).thenReturn(Optional.of(approved.get(0)));
        when(cases.findById(2L)).thenReturn(Optional.of(approved.get(1)));
        when(ai.generateUnitTests(1L, Set.of(1L, 2L))).thenReturn(new UnitTestResponseDto(List.of(generated(1L, validSource("ServiceTest", "case1")))));
        when(ai.generateUnitTests(1L, Set.of(2L))).thenThrow(LlmResponseException.provider("HTTP 503", null, 0));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(call -> call.getArgument(0));

        assertThat(service.generate(1L)).extracting("testCaseId").containsExactly(1L);

        var message = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(generationProgress).partialAfterCommit(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.any(), message.capture());
        assertThat(message.getValue()).contains("Còn 1 Test Case chưa sinh được").doesNotContain("bị chặn");
    }

    @Test
    void recoveryCallReceivesTheFailureOfTheBatchThatLostTheCase() {
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        List<TestCase> approved = List.of(approvedCase(1L, 20L), approvedCase(2L, 20L));
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(cases.findById(1L)).thenReturn(Optional.of(approved.get(0)));
        when(cases.findById(2L)).thenReturn(Optional.of(approved.get(1)));
        when(ai.generateUnitTests(1L, Set.of(1L, 2L))).thenReturn(new UnitTestResponseDto(
                List.of(generated(1L, validSource("ServiceTest", "case1"))), List.of(), "stub is never used"));
        when(ai.repairUnitTests(1L, Set.of(2L), "stub is never used")).thenReturn(new UnitTestResponseDto(
                List.of(generated(2L, validSource("ServiceTest", "case2")))));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(call -> call.getArgument(0));

        assertThat(service.generate(1L)).extracting("testCaseId").containsExactlyInAnyOrder(1L, 2L);
        verify(ai, org.mockito.Mockito.never()).generateUnitTests(1L, Set.of(2L));
    }

    @Test
    void exportLeavesOutStoredTestsThatNoLongerPassValidationAndNamesThem() throws Exception {
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.TEST_GENERATED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        TestCase good = approvedCase(1L, 20L); good.setCaseCode("TC-001");
        TestCase stale = approvedCase(2L, 20L); stale.setCaseCode("TC-002");
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(good, stale));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        UnitTest kept = new UnitTest(); kept.setTestCaseId(1L); kept.setTestClassName("KeptTest"); kept.setTestMethodName("case1"); kept.setPackageName("demo");
        kept.setFilePath("src/test/java/demo/KeptTest.java"); kept.setSourceCode("package demo; class KeptTest { @org.junit.jupiter.api.Test void case1() { } }");
        UnitTest dropped = new UnitTest(); dropped.setTestCaseId(2L); dropped.setTestClassName("DroppedTest"); dropped.setTestMethodName("case2"); dropped.setPackageName("demo");
        dropped.setFilePath("src/test/java/demo/DroppedTest.java"); dropped.setSourceCode("package demo; class DroppedTest { @org.junit.jupiter.api.Test void case2() { } }");
        when(units.findByTestCaseId(1L)).thenReturn(kept);
        when(units.findByTestCaseId(2L)).thenReturn(dropped);
        org.mockito.Mockito.lenient().doThrow(new LlmResponseException("stub is never used")).when(ai).validateExistingUnitTest(1L, dropped, null);

        when(files.mergeByClass(List.of(kept))).thenAnswer(call -> new UnitTestFileService().mergeByClass(call.getArgument(0)));
        when(files.createCoverageArchive(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList())).thenReturn(new byte[] {1});

        var archive = service.exportArchive(1L);

        assertThat(archive.skippedCaseCodes()).containsExactly("TC-002");
        assertThat(archive.caseCodesByTest()).containsExactlyEntriesOf(java.util.Map.of("demo.KeptTest#case1", "TC-001"));
        verify(files).mergeByClass(List.of(kept));
        verify(files).createCoverageArchive(org.mockito.ArgumentMatchers.argThat(entries -> entries.size() == 1),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(List.of("TC-002: stub is never used")));
        verify(units, never()).delete(dropped);
    }

    @Test
    void shownSourceHasNoGenerationMarkerButTheStoredTestKeepsIt() {
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.TEST_GENERATED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        TestCase approved = approvedCase(1L, 20L); approved.setCaseCode("TC-001");
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(approved));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        UnitTest stored = new UnitTest(); stored.setTestCaseId(1L); stored.setTestClassName("KeptTest"); stored.setTestMethodName("run"); stored.setPackageName("demo");
        String marked = "// GREYTEST_SOURCE_V1 " + "a".repeat(64) + " c3JjL21haW4vamF2YS9BLmphdmE=\npackage demo; class KeptTest { }";
        stored.setSourceCode(marked);
        when(units.findByTestCaseId(1L)).thenReturn(stored);

        assertThat(service.list(1L)).singleElement().satisfies(dto -> assertThat(dto.sourceCode()).doesNotContain("GREYTEST_SOURCE").contains("class KeptTest"));
        assertThat(stored.getSourceCode()).isEqualTo(marked);
    }

    @Test
    void generationDoesNotDeleteOldTestsWhenALateBatchFails() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        List<TestCase> approved = LongStream.rangeClosed(1, 3).mapToObj(id -> {
            TestCase testCase = new TestCase();
            testCase.setId(id);
            testCase.setTestPlanId(20L);
            testCase.setStatus(ReviewStatus.APPROVED);
            org.mockito.Mockito.lenient().when(cases.findById(id)).thenReturn(Optional.of(testCase));
            return testCase;
        }).toList();
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.<Set<Long>>any()))
                .thenAnswer(invocation -> {
                    Set<Long> ids = invocation.getArgument(1);
                    if (ids.contains(3L)) throw new LlmResponseException("timeout");
                    return new UnitTestResponseDto(ids.stream()
                            .map(id -> new GeneratedUnitTestDto(id, "ServiceTest", "case" + id,
                                    "demo", "NEW_TEST", validSource("ServiceTest", "case" + id)))
                            .toList());
                });

        assertThatThrownBy(() -> service.generate(1L)).isInstanceOf(LlmResponseException.class);
        verify(units, never()).delete(org.mockito.ArgumentMatchers.any());
        verify(units, never()).saveAll(org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void generationRenamesDuplicateMethodNamesAcrossBatches() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        List<TestCase> approved = LongStream.rangeClosed(1, 6).mapToObj(id -> {
            TestCase testCase = new TestCase();
            testCase.setId(id);
            testCase.setTestPlanId(20L);
            testCase.setStatus(ReviewStatus.APPROVED);
            when(cases.findById(id)).thenReturn(Optional.of(testCase));
            return testCase;
        }).toList();
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.<Set<Long>>any()))
                .thenAnswer(invocation -> {
                    Set<Long> ids = invocation.getArgument(1);
                    return new UnitTestResponseDto(ids.stream()
                            .map(id -> {
                                String methodName = id == 6L ? "case1" : "case" + id;
                                return new GeneratedUnitTestDto(id, "ServiceTest", methodName,
                                        "demo", "NEW_TEST", validSource("ServiceTest", methodName));
                            })
                            .toList());
                });
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.generate(1L);

        assertThat(result).extracting("testMethodName")
                .contains("case1", "case1Case6");
        assertThat(result).filteredOn(test -> test.testCaseId().equals(6L)).singleElement()
                .satisfies(test -> assertThat(test.sourceCode()).contains("void case1Case6()"));
    }

    @Test
    void supplementalRenamesOnlyMetadataTestMethodWhenHelpersShareName() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        TestCase oldCase = new TestCase();
        oldCase.setId(30L);
        oldCase.setTestPlanId(20L);
        oldCase.setStatus(ReviewStatus.APPROVED);
        TestCase newCase = new TestCase();
        newCase.setId(31L);
        newCase.setTestPlanId(20L);
        newCase.setStatus(ReviewStatus.APPROVED);
        UnitTest oldUnit = new UnitTest();
        oldUnit.setTestCaseId(30L);
        oldUnit.setPackageName("demo");
        oldUnit.setTestClassName("ServiceTest");
        oldUnit.setTestMethodName("sameScenario");
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findById(31L)).thenReturn(Optional.of(newCase));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(oldCase, newCase));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(units.findByTestCaseId(30L)).thenReturn(oldUnit);
        when(ai.generateUnitTests(1L, Set.of(31L))).thenReturn(new UnitTestResponseDto(List.of(
                new GeneratedUnitTestDto(31L, "ServiceTest", "sameScenario",
                        "demo", "NEW_TEST", "package demo; "
                                + "class OtherTest { void sameScenario(){} } "
                                + "class ServiceTest { void sameScenario(String value){} "
                                + "@org.junit.jupiter.api.Test void sameScenario(){} "
                                + "class Nested { void sameScenario(){} } }"))));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.generateSupplemental(1L, List.of(31L));

        assertThat(result).singleElement()
                .satisfies(test -> {
                    assertThat(test.testMethodName()).isEqualTo("sameScenarioCase31");
                    assertThat(test.sourceCode())
                            .contains("@org.junit.jupiter.api.Test", "void sameScenarioCase31()")
                            .contains("void sameScenario(String value)")
                            .contains("class Nested")
                            .doesNotContain("void sameScenarioCase31(String value)");
                });
    }

    @Test
    void rejectsUnsafeAiGeneratedJavaNames() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        TestCase testCase = new TestCase();
        testCase.setId(31L);
        testCase.setTestPlanId(20L);
        testCase.setStatus(ReviewStatus.APPROVED);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(cases.findById(31L)).thenReturn(Optional.of(testCase));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(ai.generateUnitTests(1L, java.util.Set.of(31L))).thenReturn(new UnitTestResponseDto(List.of(
                new GeneratedUnitTestDto(31L, "../../Evil", "writesOutsideZip",
                        "demo", "NEW_TEST", "class Evil {}"))));

        assertThatThrownBy(() -> service.generateSupplemental(1L, List.of(31L)))
                .isInstanceOf(LlmResponseException.class);
        verify(units, never()).saveAll(org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void generationResumeOnlyGeneratesMissingUnitTests() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);

        TestCase case1 = approvedCase(1L, 20L);
        TestCase case2 = approvedCase(2L, 20L);

        UnitTest existingUnit1 = new UnitTest();
        existingUnit1.setId(101L);
        existingUnit1.setTestCaseId(1L);

        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(case1, case2));
        when(cases.findById(2L)).thenReturn(Optional.of(case2));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(units.findByTestCaseId(1L)).thenReturn(existingUnit1);
        when(units.findByTestCaseId(2L)).thenReturn(null);

        when(ai.generateUnitTests(1L, Set.of(2L))).thenReturn(new UnitTestResponseDto(List.of(
                new GeneratedUnitTestDto(2L, "ServiceTest", "case2",
                        "demo", "NEW_TEST", validSource("ServiceTest", "case2")))));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.generate(1L, (String) null, true);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).testCaseId()).isEqualTo(2L);
        verify(ai).generateUnitTests(1L, Set.of(2L));
        verify(ai, never()).generateUnitTests(1L, Set.of(1L));
        verify(units, never()).delete(existingUnit1);
    }

    @Test
    void generationResumeRegeneratesUnitTestBuiltFromOldSourceVersion() {
        // Project 2113: UT cũ qua kiểm tra ngữ nghĩa nhưng dấu phiên bản source đã lệch; xuất file sẽ từ chối nên phải sinh lại.
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        project.setStoragePath("/tmp/greytest-source");
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        TestCase case1 = approvedCase(1L, 20L);
        UnitTest stale = new UnitTest();
        stale.setId(101L);
        stale.setTestCaseId(1L);

        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(case1));
        when(cases.findById(1L)).thenReturn(Optional.of(case1));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(units.findByTestCaseId(1L)).thenReturn(stale);
        var provenance = org.mockito.Mockito.mock(com.greytest.service.generation.UnitTestExportProvenanceService.class);
        when(provenance.prepareValidated(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(List.of(stale)), org.mockito.ArgumentMatchers.any()))
                .thenThrow(new IllegalArgumentException("được sinh từ phiên bản source cũ"));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "exportProvenance", provenance);
        when(ai.generateUnitTests(1L, Set.of(1L))).thenReturn(new UnitTestResponseDto(List.of(
                new GeneratedUnitTestDto(1L, "ServiceTest", "case1", "demo", "NEW_TEST", validSource("ServiceTest", "case1")))));
        when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        service.generate(1L, (String) null, true);

        verify(ai).generateUnitTests(1L, Set.of(1L));
    }

    private com.greytest.service.generation.UnitTestExportProvenanceService exportFixture() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.TEST_GENERATED);
        TestPlan plan = new TestPlan();
        plan.setId(20L);
        plan.setProjectId(1L);
        plan.setStatus(ReviewStatus.APPROVED);
        UnitTest stored = new UnitTest();
        stored.setTestCaseId(1L);
        stored.setSourceCode("class ServiceTest { }");
        stored.setFilePath("ServiceTest.java");
        var provenance = org.mockito.Mockito.mock(com.greytest.service.generation.UnitTestExportProvenanceService.class);
        var rules = org.mockito.Mockito.mock(com.greytest.repository.BusinessRuleRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "exportProvenance", provenance);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "rules", rules);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(approvedCase(1L, 20L)));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(plans.findByProjectId(1L)).thenReturn(List.of(plan));
        when(rules.findByProjectId(1L)).thenReturn(List.of());
        when(units.findByTestCaseId(1L)).thenReturn(stored);
        org.mockito.Mockito.lenient().when(provenance.prepare(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> call.getArgument(1));
        return provenance;
    }

    @Test
    void repeatedFileListingReusesTheValidatedExportUntilATestChanges() {
        var provenance = exportFixture();

        service.listFiles(1L);
        service.listFiles(1L);
        verify(provenance, org.mockito.Mockito.times(1)).prepare(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any());

        units.findByTestCaseId(1L).setSourceCode("class ServiceTest { void changed() { } }");
        service.listFiles(1L);
        verify(provenance, org.mockito.Mockito.times(2)).prepare(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void exportRevalidatesOnlyTestsChangedSinceTheirLastValidation() {
        // Sandbox gọi export trước mỗi lần chạy; sau vòng AI sửa chỉ vài test đổi, không kiểm tra lại cả ~200 test.
        exportFixture();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "exportProvenance", null);
        service.exportArchive(1L);
        service.exportArchive(1L);
        verify(ai, org.mockito.Mockito.times(1)).validateExistingUnitTest(org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        units.findByTestCaseId(1L).setSourceCode("class ServiceTest { void changed() { } }");
        service.exportArchive(1L);
        verify(ai, org.mockito.Mockito.times(2)).validateExistingUnitTest(org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void exportValidatesManyTestsInParallelAndStillSkipsOnlyTheInvalidOneInOrder() {
        var provenance = exportFixture();
        List<TestCase> approved = new java.util.ArrayList<>(List.of(approvedCase(1L, 20L)));
        Map<Long, UnitTest> stored = new java.util.HashMap<>(Map.of(1L, units.findByTestCaseId(1L)));
        for (long id = 2; id <= 24; id++) {
            approved.add(approvedCase(id, 20L));
            UnitTest test = new UnitTest(); test.setTestCaseId(id); test.setSourceCode("class T" + id + " { }"); test.setFilePath("T" + id + ".java");
            stored.put(id, test);
        }
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(units.findByTestCaseId(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call -> stored.get(call.<Long>getArgument(0)));
        when(provenance.inExportScope(org.mockito.ArgumentMatchers.any())).thenAnswer(call -> call.<java.util.function.Supplier<?>>getArgument(0).get());
        when(provenance.prepareValidated(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> call.getArgument(1));
        Set<String> threads = java.util.concurrent.ConcurrentHashMap.newKeySet();
        org.mockito.Mockito.doAnswer(call -> {
            threads.add(Thread.currentThread().getName());
            if (call.<UnitTest>getArgument(1).getTestCaseId() == 7L) throw new LlmResponseException("invalid");
            return null;
        }).when(ai).validateExistingUnitTest(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        var archive = service.exportArchive(1L);

        assertThat(archive.skippedCaseCodes()).containsExactly(approved.get(6).getCaseCode());
        assertThat(threads).hasSizeGreaterThan(1).allMatch(name -> name.startsWith("greytest-export-validate"));
        verify(ai, org.mockito.Mockito.times(24)).validateExistingUnitTest(org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void secondResumeDoesNotRevalidateUnchangedStoredTests() {
        exportFixture();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "exportProvenance", null);
        Project project = projects.findById(1L).orElseThrow();
        project.setStatus(ProjectStatus.TEST_GENERATED);
        when(projects.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
        service.generate(1L, (String) null, true);
        service.generate(1L, (String) null, true);
        verify(ai, org.mockito.Mockito.times(1)).validateExistingUnitTest(org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void downloadAfterFileListingDoesNotValidateAgain() {
        exportFixture();

        service.listFiles(1L);
        service.exportArchive(1L);

        verify(ai, never()).validateExistingUnitTest(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void perServiceModeSendsAllCasesOfOneTestedClassInOneRequest() {
        assertFirstPerServiceRequest(5, Set.of(1L, 2L, 3L, 4L, 5L));
    }

    @Test
    void perServiceModeSplitsALargeServiceAtTheCaseLimit() {
        assertFirstPerServiceRequest(3, Set.of(1L, 2L, 3L));
    }

    @Test
    void perServiceModeSplitsAServiceIntoEvenBatches() {
        // 5 case, giới hạn 4: chia 3 + 2 thay vì 4 + 1 để batch chậm nhất không kéo dài cả bước.
        assertFirstPerServiceRequest(4, Set.of(1L, 2L, 3L));
    }

    @Test
    void perServiceModeStartsTheLargestBatchFirst() {
        // Case của service nhỏ đứng trước vẫn để batch lớn (lâu nhất) chạy đầu tiên.
        assertFirstPerServiceRequest(5, Set.of(1L, 2L, 3L, 4L, 5L), true);
    }

    private void assertFirstPerServiceRequest(int maxCases, Set<Long> expected) {
        assertFirstPerServiceRequest(maxCases, expected, false);
    }

    private void assertFirstPerServiceRequest(int maxCases, Set<Long> expected, boolean smallServiceFirst) {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        // 5 case của class 100 (nhiều hơn batch thường) và 1 case của class 200.
        List<TestCase> large = List.of(approvedCase(1L, 20L), approvedCase(2L, 20L), approvedCase(3L, 20L),
                approvedCase(4L, 20L), approvedCase(5L, 20L));
        List<TestCase> approved = new java.util.ArrayList<>(large);
        approved.add(approvedCase(smallServiceFirst ? 0L : 6L, 21L));
        var rules = org.mockito.Mockito.mock(com.greytest.repository.BusinessRuleRepository.class);
        var methods = org.mockito.Mockito.mock(com.greytest.repository.JavaMethodRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "rules", rules);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "methods", methods);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "unitTestPerService", true);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "unitTestPerServiceMaxCases", maxCases);
        for (long[] row : new long[][] {{20L, 30L, 40L, 100L}, {21L, 31L, 41L, 200L}}) {
            TestPlan plan = new TestPlan();
            plan.setStatus(ReviewStatus.APPROVED);
            plan.setId(row[0]);
            plan.setProjectId(1L);
            plan.setBusinessRuleId(row[1]);
            var rule = new com.greytest.entity.BusinessRule();
            rule.setMethodId(row[2]);
            var method = new com.greytest.entity.JavaMethod();
            method.setClassId(row[3]);
            when(plans.findById(row[0])).thenReturn(Optional.of(plan));
            when(rules.findById(row[1])).thenReturn(Optional.of(rule));
            when(methods.findById(row[2])).thenReturn(Optional.of(method));
        }
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(ai.generateUnitTests(1L, expected)).thenThrow(new LlmResponseException("stop after grouping"));

        assertThatThrownBy(() -> service.generate(1L, (String) null, false)).isInstanceOf(LlmResponseException.class);

        verify(ai).generateUnitTests(1L, expected);
        // Batch lớn chạy trước và dừng lượt sinh tuần tự, nên batch nhỏ của class 200 chưa được gọi.
        if (smallServiceFirst) verify(ai, never()).generateUnitTests(1L, Set.of(0L));
        verify(ai, never()).generateUnitTests(1L, Set.of(1L, 2L, 3L, 4L));
    }

    @Test
    void resumeKeepsOriginalBatchNumbersInProgress() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        int batchSize = com.greytest.service.agent.GenerationContextBuilder.MAX_UNIT_TEST_CASES;
        List<TestCase> approved = LongStream.rangeClosed(1, batchSize + 1)
                .mapToObj(id -> approvedCase(id, 20L))
                .toList();
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        for (long id = 1; id <= batchSize; id++) {
            UnitTest existing = new UnitTest();
            existing.setTestCaseId(id);
            when(units.findByTestCaseId(id)).thenReturn(existing);
        }
        when(units.findByTestCaseId((long) batchSize + 1)).thenReturn(null);
        when(ai.generateUnitTests(1L, Set.of((long) batchSize + 1)))
                .thenThrow(new LlmResponseException("stop after progress setup"));

        assertThatThrownBy(() -> service.generate(1L, (String) null, true))
                .isInstanceOf(LlmResponseException.class);

        ArgumentCaptor<List<String>> labels = ArgumentCaptor.forClass(List.class);
        verify(generationProgress).resume(
                org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(com.greytest.dto.GenerationProgressStage.UNIT_TEST),
                labels.capture(),
                org.mockito.ArgumentMatchers.eq(Set.of(0)),
                org.mockito.ArgumentMatchers.contains("batch 2/2"));
        assertThat(labels.getValue()).contains(
                "Sinh Unit Test - batch 1/2: TC-1, TC-2, TC-3, TC-4",
                "Sinh Unit Test - batch 2/2: TC-5");
    }

    @Test
    void resumeKeepsProgressSnapshotWhenNoBatchIsFullyPersistedYet() {
        Project project = new Project();
        project.setId(1L);
        project.setStatus(ProjectStatus.CASE_APPROVED);
        int batchSize = com.greytest.service.agent.GenerationContextBuilder.MAX_UNIT_TEST_CASES;
        List<TestCase> approved = LongStream.rangeClosed(1, batchSize + 1)
                .mapToObj(id -> approvedCase(id, 20L))
                .toList();
        TestPlan plan = new TestPlan();
        plan.setStatus(ReviewStatus.APPROVED);
        plan.setId(20L);
        plan.setProjectId(1L);
        UnitTest partialUnit = new UnitTest();
        partialUnit.setTestCaseId(1L);

        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        when(units.findByTestCaseId(1L)).thenReturn(partialUnit);
        when(units.findByTestCaseId(org.mockito.ArgumentMatchers.longThat(id -> id > 1L))).thenReturn(null);
        when(ai.generateUnitTests(
                org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.<Long>anySet()))
                .thenThrow(new LlmResponseException("stop after resume setup"));

        assertThatThrownBy(() -> service.generate(1L, (String) null, true))
                .isInstanceOf(LlmResponseException.class);

        verify(generationProgress).resume(
                org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(com.greytest.dto.GenerationProgressStage.UNIT_TEST),
                org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.eq(Set.of()),
                org.mockito.ArgumentMatchers.contains("batch 1/2, batch 2/2"));
        verify(generationProgress, never()).start(
                org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(com.greytest.dto.GenerationProgressStage.UNIT_TEST),
                org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void repairGroupsRunConcurrentlyButReturnPreviousTestsInInputOrder() throws Exception {
        var failures = repairFixture(2, false);
        var secondEntered = new java.util.concurrent.CountDownLatch(1);
        when(ai.repairUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anySet(),
                org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> {
            Set<Long> ids = call.getArgument(1);
            assertThat(GenerationJobContext.actorUserId()).isEqualTo(7L);
            if (ids.contains(1L)) assertThat(secondEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            else secondEntered.countDown();
            assertThat(call.<String>getArgument(2)).contains("failed to compile or failed during execution", "COMPILATION ERROR:",
                    "approved inputs and expected result", "Never weaken, delete or invert an assertion");
            return repairResponse(ids, false);
        });
        try (var executor = new RepairExecutor(2)) {
            org.springframework.test.util.ReflectionTestUtils.setField(service, "batchExecutor", executor.executor);
            var previous = GenerationJobContext.withActor(7L, () -> service.repairFailing(1L, failures));
            assertThat(previous).extracting(UnitTest::getTestCaseId).containsExactly(1L, 2L);
            verify(transactionManager, org.mockito.Mockito.times(2)).commit(org.mockito.ArgumentMatchers.any());
        }
    }

    @Test
    void repairSpreadsFewFailuresOfOneClassAcrossParallelRequests() {
        // 4 test lỗi cùng một lớp, 4 luồng: mỗi test một request để sửa song song thay vì một request 4 test.
        var failures = repairFixture(4, true);
        var sizes = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
        when(ai.repairUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anySet(),
                org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> {
            Set<Long> ids = call.getArgument(1);
            sizes.add(ids.size());
            return repairResponse(ids, true);
        });
        try (var executor = new RepairExecutor(4)) {
            org.springframework.test.util.ReflectionTestUtils.setField(service, "batchExecutor", executor.executor);
            assertThat(service.repairFailing(1L, failures)).extracting(UnitTest::getTestCaseId).containsExactly(1L, 2L, 3L, 4L);
            assertThat(sizes).hasSize(4).containsOnly(1);
        }
    }

    @Test
    void repairGroupsKeepTheThirtyTestCapAndFiveCaseGroupLimit() {
        var failures = repairFixture(31, true);
        when(ai.repairUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anySet(),
                org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> {
            Set<Long> ids = call.getArgument(1);
            assertThat(ids).hasSize(5);
            return repairResponse(ids, true);
        });
        try (var executor = new RepairExecutor(3)) {
            org.springframework.test.util.ReflectionTestUtils.setField(service, "batchExecutor", executor.executor);
            assertThat(service.repairFailing(1L, failures)).extracting(UnitTest::getTestCaseId)
                    .containsExactlyElementsOf(LongStream.rangeClosed(1, 30).boxed().toList());
            verify(ai, org.mockito.Mockito.times(6)).repairUnitTests(org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        }
    }

    @Test
    void repairQuotaFailureStopsQueuedGroups() {
        var failures = repairFixture(3, false);
        when(ai.repairUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anySet(),
                org.mockito.ArgumentMatchers.anyString())).thenThrow(new com.greytest.exception.UsageQuotaExceededException("quota"));
        var logs=new java.util.ArrayList<String>();
        GenerationJobContext.bind(7L,logs::add);
        try (var executor = new RepairExecutor(1)) {
            org.springframework.test.util.ReflectionTestUtils.setField(service, "batchExecutor", executor.executor);
            assertThat(service.repairFailing(1L, failures)).isEmpty();
            verify(ai).repairUnitTests(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
            verify(units, never()).saveAll(org.mockito.ArgumentMatchers.any());
        } finally { GenerationJobContext.clear(); }
        assertThat(logs).containsExactly("Đã hết quota LLM; dừng AI sửa Unit Test. Các test đã đạt được giữ lại.");
    }

    @Test
    void repairGroupsValidateEachResponseAndKeepOtherGroups() {
        var failures = repairFixture(3, false);
        failures.add(0, new UnitTestService.TestFailure("demo.Service3Test", "case3", "assertion mismatch", true));
        when(ai.repairUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anySet(),
                org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> {
            Set<Long> ids = call.getArgument(1);
            if (ids.contains(1L)) return new UnitTestResponseDto(List.of(new GeneratedUnitTestDto(1L, "WrongClass", "case1",
                    "demo", "NEW_TEST", validSource("WrongClass", "case1"))));
            if (ids.contains(2L)) throw new LlmResponseException("invalid output");
            return repairResponse(ids, false);
        });
        try (var executor = new RepairExecutor(3)) {
            org.springframework.test.util.ReflectionTestUtils.setField(service, "batchExecutor", executor.executor);
            assertThat(service.repairFailing(1L, failures)).extracting(UnitTest::getTestCaseId).containsExactly(3L);
            verify(units).saveAll(org.mockito.ArgumentMatchers.argThat(saved -> {
                var tests = new java.util.ArrayList<UnitTest>(); saved.forEach(tests::add);
                return tests.size() == 1 && tests.get(0).getTestCaseId().equals(3L);
            }));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"_Fixture2Test", "_GreyTest_1Test", "_GreyTest_1_2Test"})
    void compilerFailuresInRenamedExportFixturesMatchTheStoredTest(String suffix) {
        var failures = repairFixture(1, false);
        failures.set(0, new UnitTestService.TestFailure("demo.Service1Test" + suffix, "case1", "COMPILATION ERROR: bad stub", false));
        when(ai.repairUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(Set.of(1L)),
                org.mockito.ArgumentMatchers.anyString())).thenReturn(repairResponse(Set.of(1L), false));
        assertThat(service.repairFailing(1L, failures)).singleElement().satisfies(previous ->
                assertThat(previous.getTestClassName()).isEqualTo("Service1Test"));
    }

    @Test
    void doesNotApplyExportFixtureAliasesToRuntimeFailuresInHandwrittenTests() {
        repairFixture(1, false);
        assertThat(service.repairFailing(1L, List.of(new UnitTestService.TestFailure(
                "demo.Service1Test_Fixture2Test", "case1", "NullPointerException", false)))).isEmpty();
        verify(ai, never()).repairUnitTests(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void repairsRuntimeFixtureAliasWhenTheMethodWasMatchedToTheExport() {
        repairFixture(1, false);
        when(ai.repairUnitTests(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(Set.of(1L)),
                org.mockito.ArgumentMatchers.anyString())).thenReturn(repairResponse(Set.of(1L), false));
        assertThat(service.repairFailing(1L, List.of(new UnitTestService.TestFailure(
                "demo.Service1Test_Fixture2Test", "case1", "EXPORTED TEST: Mockito verification failure", false))))
                .extracting(UnitTest::getTestCaseId).containsExactly(1L);
    }

    private List<UnitTestService.TestFailure> repairFixture(int count, boolean sameClass) {
        Project project = new Project(); project.setId(1L); project.setStatus(ProjectStatus.TEST_GENERATED);
        TestPlan plan = new TestPlan(); plan.setId(20L); plan.setProjectId(1L); plan.setStatus(ReviewStatus.APPROVED);
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(plans.findById(20L)).thenReturn(Optional.of(plan));
        var approved = LongStream.rangeClosed(1, count).mapToObj(id -> approvedCase(id, 20L)).toList();
        when(cases.findByProjectId(org.mockito.ArgumentMatchers.any())).thenReturn(approved);
        org.mockito.Mockito.lenient().when(cases.findById(org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(call -> Optional.of(approved.get(call.<Long>getArgument(0).intValue() - 1)));
        Map<Long, UnitTest> stored = new java.util.concurrent.ConcurrentHashMap<>();
        var failures = new java.util.ArrayList<UnitTestService.TestFailure>();
        for (long id = 1; id <= count; id++) {
            String name = sameClass ? "ServiceTest" : "Service" + id + "Test";
            UnitTest old = new UnitTest(); old.setTestCaseId(id); old.setPackageName("demo"); old.setTestClassName(name);
            old.setTestMethodName("case" + id); old.setSourceCode(validSource(name, "case" + id)); stored.put(id, old);
            failures.add(new UnitTestService.TestFailure("demo." + name, "case" + id, "COMPILATION ERROR: bad stub", false));
        }
        when(units.findByTestCaseId(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call -> stored.get(call.<Long>getArgument(0)));
        org.mockito.Mockito.lenient().when(units.saveAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer(call -> {
            List<UnitTest> saved = call.getArgument(0); saved.forEach(unit -> stored.put(unit.getTestCaseId(), unit)); return saved;
        });
        return failures;
    }

    private UnitTestResponseDto repairResponse(Set<Long> ids, boolean sameClass) {
        return new UnitTestResponseDto(ids.stream().sorted(java.util.Comparator.reverseOrder()).map(id -> {
            String name = sameClass ? "ServiceTest" : "Service" + id + "Test";
            return new GeneratedUnitTestDto(id, name, "case" + id, "demo", "NEW_TEST", validSource(name, "case" + id));
        }).toList());
    }

    private static class RepairExecutor implements AutoCloseable {
        final LlmBatchExecutor executor;
        RepairExecutor(int concurrency) { executor = new LlmBatchExecutor(concurrency, 0, 0); }
        @Override public void close() { executor.shutdown(); }
    }

    private static TestCase approvedCase(Long id, Long planId) {
        TestCase testCase = new TestCase();
        testCase.setId(id);
        testCase.setTestPlanId(planId);
        testCase.setCaseCode("TC-" + id);
        testCase.setTraceSource("BR-1 -> TP-1");
        testCase.setStatus(ReviewStatus.APPROVED);
        return testCase;
    }

    private GeneratedUnitTestDto generated(Long caseId, String sourceCode) {
        return new GeneratedUnitTestDto(caseId, "ServiceTest", "case" + caseId,
                "demo", "NEW_TEST", sourceCode);
    }

    private String validSource(String className, String methodName) {
        return "package demo; class " + className
                + " { @org.junit.jupiter.api.Test void " + methodName + "(){} }";
    }
}
