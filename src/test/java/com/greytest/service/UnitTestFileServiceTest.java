package com.greytest.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipInputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;

import com.greytest.entity.UnitTest;

class UnitTestFileServiceTest {

    private final UnitTestFileService service = new UnitTestFileService();

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false,false", "true,false,false", "true,true,false", "true,false,true"})
    void unixFastRerunOnlyDeletesTestOutputsAndKeepsDefaultMavenArguments(boolean fast, boolean compileFails, boolean empty,
            @org.junit.jupiter.api.io.TempDir Path workspace) throws Exception {
        Path shell = Path.of(System.getProperty("os.name").startsWith("Windows")
                ? "C:/Program Files/Git/bin/bash.exe" : "/bin/sh");
        Assumptions.assumeTrue(Files.isRegularFile(shell));
        var file = new com.greytest.dto.UnitTestFileDto("src/test/java/demo/ShopTest.java", "ShopTest", "demo", 1,
                List.of("TC-1"), "package demo; class ShopTest { @org.junit.jupiter.api.Test void first() {} }");
        for (var entry : zipEntries(empty ? service.createEmptySandboxArchive() : service.createCoverageArchive(List.of(file))).entrySet()) {
            Path target = workspace.resolve(entry.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, entry.getValue());
        }
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        Files.createDirectories(workspace.resolve(".mvn/wrapper"));
        Files.writeString(workspace.resolve(".mvn/wrapper/maven-wrapper.properties"), "");
        for (String output : List.of("target/classes/Main.class", "target/test-classes/Old.class",
                "target/surefire-reports/TEST-old.xml", "target/jacoco.exec", "target/site/jacoco/jacoco.xml")) {
            Path target = workspace.resolve(output);
            Files.createDirectories(target.getParent());
            Files.writeString(target, "old");
        }
        Files.writeString(workspace.resolve("mvnw"), """
                [ "$1" = "-v" ] && exit 0
                printf '%s\\n' "$*" >> maven-args.txt
                if [ "$1" = "clean" ] || [ "$1" = "test-compile" ]; then
                  if [ "${GREYTEST_FAST_RERUN:-}" = "1" ]; then
                    for output in target/test-classes/Old.class target/surefire-reports/TEST-old.xml target/jacoco.exec target/site/jacoco/jacoco.xml; do
                      [ ! -e "$output" ] || exit 9
                    done
                  fi
                  [ "${GREYTEST_FAKE_COMPILATION_FAILURE:-}" != "1" ] || exit 1
                  mkdir -p target/test-classes
                  [ "${GREYTEST_ALLOW_EMPTY:-}" = "1" ] || touch target/test-classes/New.class
                else
                  mkdir -p target/site/jacoco
                  echo '<report/>' > target/site/jacoco/jacoco.xml
                fi
                """);
        var process = new ProcessBuilder(shell.toString(), "run-greytest-coverage.sh", "-B", "-ntp")
                .directory(workspace.toFile()).redirectErrorStream(true);
        process.environment().remove("GREYTEST_FAST_RERUN");
        if (fast) process.environment().put("GREYTEST_FAST_RERUN", "1");
        if (compileFails) process.environment().put("GREYTEST_FAKE_COMPILATION_FAILURE", "1");
        Process run = process.start();
        assertThat(run.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(run.exitValue()).withFailMessage(new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(compileFails ? 1 : 0);
        List<String> arguments = Files.readAllLines(workspace.resolve("maven-args.txt"));
        assertThat(arguments).hasSize(compileFails ? 1 : 2);
        assertThat(arguments.get(0)).isEqualTo((fast ? "" : "clean ") + "test-compile -Dmaven.test.skip=false "
                + "-Dfile.encoding=UTF-8 -Dproject.build.sourceEncoding=UTF-8 -Dproject.reporting.outputEncoding=UTF-8 -B -ntp");
        assertThat(Files.readString(workspace.resolve("target/classes/Main.class"))).isEqualTo("old");
        assertThat(Files.exists(workspace.resolve("target/test-classes/Old.class"))).isEqualTo(!fast);
        if(empty){
            assertThat(arguments.get(1)).contains("-Dtest=__GreyTestEmptyPackage__", "-Dsurefire.failIfNoSpecifiedTests=false", "-DfailIfNoTests=false");
            assertThat(workspace.resolve("target/test-classes/New.class")).doesNotExist();
            assertThat(Files.size(workspace.resolve("target/jacoco.exec"))).isZero();
        }
        if (compileFails) assertThat(workspace.resolve("target/site/jacoco/jacoco.xml")).doesNotExist();
    }

    @Test
    void coverageScriptsSelectEveryTestClassInAFile() throws Exception {
        var file = new com.greytest.dto.UnitTestFileDto("src/test/java/com/example/UserServiceTest.java", "UserServiceTest", "com.example", 2,
                List.of("TC-001", "TC-002"), "package com.example; import org.junit.jupiter.api.Test; public class UserServiceTest { @Test void a() {} } "
                        + "class UserServiceTest_Fixture2Test { @Test void b() {} } class Helper {}");

        Map<String, String> entries = zipEntries(service.createCoverageArchive(List.of(file)));

        assertThat(entries.get("run-greytest-coverage.cmd"))
                .contains("-Dtest=com.example.UserServiceTest,com.example.UserServiceTest_Fixture2Test")
                .contains("--tests \"com.example.UserServiceTest\" --tests \"com.example.UserServiceTest_Fixture2Test\"")
                .doesNotContain("com.example.Helper");
    }

    @Test
    void mergePreservesSourceVersionsFromEveryRecord() {
        String first = "// GREYTEST_SOURCE_V1 " + "a".repeat(64) + " c3JjL21haW4vamF2YS9BLmphdmE=\n"
                + "package com.example; class UserServiceTest { void first() {} }";
        String second = "// GREYTEST_SOURCE_V1 " + "b".repeat(64) + " c3JjL21haW4vamF2YS9CLmphdmE=\n"
                + "package com.example; class UserServiceTest { void second() {} }";

        String merged = service.mergeByClass(List.of(test(1L, "first", first), test(2L, "second", second)))
                .get(0).sourceCode();

        assertThat(merged).contains("GREYTEST_SOURCE_V1 " + "a".repeat(64),
                "GREYTEST_SOURCE_V1 " + "b".repeat(64));
    }

    private UnitTest test(Long caseId, String methodName, String source) {
        UnitTest unitTest = new UnitTest();
        unitTest.setTestCaseId(caseId);
        unitTest.setTestClassName("UserServiceTest");
        unitTest.setPackageName("com.example");
        unitTest.setTestMethodName(methodName);
        unitTest.setFilePath("src/test/java/com/example/UserServiceTest.java");
        unitTest.setSourceCode(source);
        return unitTest;
    }

    @Test
    void gopCacTestCungClassThanhMotFile() {
        String source1 = """
                package com.example;
                import org.junit.jupiter.api.Test;
                import org.mockito.Mock;
                public class UserServiceTest {
                    @Mock
                    private UserRepository userRepository;
                    @Test
                    void create_Valid() { }
                }
                """;
        String source2 = """
                package com.example;
                import org.junit.jupiter.api.Test;
                import java.util.Optional;
                public class UserServiceTest {
                    @Mock
                    private UserRepository userRepository;
                    @Test
                    void findById_Existing() { }
                }
                """;

        var merged = service.mergeByClass(List.of(
                test(1L, "create_Valid", source1),
                test(2L, "findById_Existing", source2)));

        assertThat(merged).hasSize(1);
        var file = merged.get(0);
        assertThat(file.caseIds()).containsExactly(1L, 2L);
        // Cả 2 @Test method nằm trong 1 class, field mock không bị nhân đôi
        assertThat(file.sourceCode()).contains("create_Valid", "findById_Existing", "import java.util.Optional;");
        assertThat(countOf(file.sourceCode(), "class UserServiceTest")).isEqualTo(1);
        assertThat(countOf(file.sourceCode(), "private UserRepository userRepository")).isEqualTo(1);
    }

    @Test
    void motTestMotFileGiuNguyenSource() {
        String source = "package com.example;\npublic class UserServiceTest { }\n";
        var merged = service.mergeByClass(List.of(test(1L, "any", source)));

        assertThat(merged).hasSize(1);
        assertThat(merged.get(0).sourceCode()).isEqualTo(source);
    }

    @Test
    void parseLoiThiTuChoiKhongTaoFileJavaKhongChayDuoc() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.mergeByClass(List.of(
                test(1L, "a", "khong phai java {{{"),
                test(2L, "b", "cung khong phai java"))))
                .isInstanceOf(com.greytest.exception.StorageException.class)
                .hasMessageContaining("Không gộp được Unit Test");
    }

    @Test
    void chiLoaiFieldTrungTrongDeclarationNhieuBien() {
        String source1 = "package com.example; class UserServiceTest { Object repository; void first(){} }";
        String source2 = "package com.example; class UserServiceTest { Object repository, auditRepository; void second(){} }";

        var source = service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))).get(0).sourceCode();

        assertThat(countOf(source, "repository;")).isEqualTo(1);
        assertThat(source).contains("auditRepository");
    }

    @Test
    void mergeDungTestClassKhiHelperClassDungTruoc() {
        String source1 = "package com.example; class Support {} class UserServiceTest { void first(){} }";
        String source2 = "package com.example; class Support {} class UserServiceTest { void second(){} }";

        var source = service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))).get(0).sourceCode();

        assertThat(source).contains("void first()", "void second()");
    }

    @Test
    void mergeKhongLapConstructorVaNestedClass() {
        String source1 = "package com.example; class UserServiceTest { UserServiceTest(){} class Fixture {} void first(){} }";
        String source2 = "package com.example; class UserServiceTest { UserServiceTest(){} class Fixture {} void second(){} }";

        var source = service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))).get(0).sourceCode();

        assertThat(countOf(source, "UserServiceTest()")).isEqualTo(1);
        assertThat(countOf(source, "class Fixture")).isEqualTo(1);
    }

    @Test
    void mergeTuChoiNestedClassTrungTenNhungKhacNoiDung() {
        String source1 = "package com.example; class UserServiceTest { class Fixture { String value = \"a b\"; } void first(){} }";
        String source2 = "package com.example; class UserServiceTest { class Fixture { String value = \"ab\"; } void second(){} }";

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))))
                .isInstanceOf(com.greytest.exception.StorageException.class)
                .hasMessageContaining("Xung dot nested class");
    }

    @Test
    void mergeGopEnumConstantsKhiHaiTestDungCungNestedEnumKhacEntries() {
        String source1 = "package com.example; class UserServiceTest { enum TestEventType { APPOINTMENT_CREATED } void first(){} }";
        String source2 = "package com.example; class UserServiceTest { enum TestEventType { PAYMENT_UPDATED } void second(){} }";

        var merged = service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))).get(0).sourceCode();

        assertThat(merged).contains("enum TestEventType", "APPOINTMENT_CREATED", "PAYMENT_UPDATED");
    }

    @Test
    void mergeGiuImportDauTienKhiHaiTestDungCungTenImportKhacPackage() {
        String source1 = "package com.example; import a.Status; class UserServiceTest { Status firstStatus; void first(){} }";
        String source2 = "package com.example; import b.Status; class UserServiceTest { Status secondStatus; void second(){ Status.valueOf(\"OK\"); } }";

        var source = service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))).get(0).sourceCode();

        assertThat(source).contains("import a.Status;", "b.Status secondStatus;", "b.Status.valueOf(\"OK\")", "void first()", "void second()")
                .doesNotContain("import b.Status;");
    }

    @Test
    void mergeTuChoiHaiWildcardImportKhacPackage() {
        String source1 = "package com.example; import a.*; class UserServiceTest { Status firstStatus; void first(){} }";
        String source2 = "package com.example; import b.*; class UserServiceTest { Status secondStatus; void second(){} }";

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))))
                .isInstanceOf(com.greytest.exception.StorageException.class)
                .hasMessageContaining("Xung dot wildcard import");
    }

    @Test
    void qualifiesExplicitImportWhenBaseFileUsesWildcardImport() {
        String source1 = "package com.example; import a.*; class UserServiceTest { Status firstStatus; void first(){} }";
        String source2 = "package com.example; import b.Status; class UserServiceTest { Status secondStatus; void second(){} }";

        var source = service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))).get(0).sourceCode();

        assertThat(source).contains("import a.*;", "b.Status secondStatus")
                .doesNotContain("import b.Status;");
    }

    @Test
    void rejectsWildcardImportWhenBaseFileUsesExplicitImport() {
        String source1 = "package com.example; import a.Status; class UserServiceTest { Status firstStatus; void first(){} }";
        String source2 = "package com.example; import b.*; class UserServiceTest { Status secondStatus; void second(){} }";

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))))
                .isInstanceOf(com.greytest.exception.StorageException.class)
                .hasMessageContaining("wildcard");
    }

    @Test
    void allowsStaticWildcardImportsAlongsideNormalImports() {
        String source1 = "package com.example; import java.util.List; import static org.mockito.Mockito.*; "
                + "class UserServiceTest { List<String> list; void first(){ when(null).thenReturn(null); } }";
        String source2 = "package com.example; import java.util.Map; import static org.junit.jupiter.api.Assertions.*; "
                + "class UserServiceTest { Map<String, String> map; void second(){ assertTrue(true); } }";

        var source = service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))).get(0).sourceCode();

        assertThat(source)
                .contains("import static org.mockito.Mockito.*;")
                .contains("import static org.junit.jupiter.api.Assertions.*;")
                .contains("import java.util.List;")
                .contains("import java.util.Map;")
                .contains("void first()")
                .contains("void second()");
    }

    @Test
    void separatesConflictingStaticImportsWithoutChangingTheirBindings() {
        String source1 = "package com.example; import static a.Assertions.assertThat; "
                + "class UserServiceTest { void first(){ assertThat(true); } }";
        String source2 = "package com.example; import static b.Assertions.assertThat; "
                + "class UserServiceTest { void second(){ assertThat(true); } }";

        var files = service.mergeByClass(List.of(test(1L, "first", source1), test(2L, "second", source2)));
        assertThat(files).hasSize(2);
        assertThat(files.get(0).sourceCode()).contains("import static a.Assertions.assertThat;")
                .doesNotContain("import static b.Assertions.assertThat;");
        assertThat(files.get(1).sourceCode()).contains("import static b.Assertions.assertThat;")
                .doesNotContain("import static a.Assertions.assertThat;");
    }

    @Test
    void preservesHelperOverloadsInSeparateFixtureFiles() {
        String source1 = "package com.example; class UserServiceTest { Object build(){return null;} void first(){} }";
        String source2 = "package com.example; class UserServiceTest { Object build(String id){return null;} void second(){} }";

        var files = service.mergeByClass(List.of(test(1L, "first", source1), test(2L, "second", source2)));

        assertThat(files).hasSize(2);
        assertThat(files.get(0).sourceCode()).contains("build()", "void first()").doesNotContain("build(String id)");
        assertThat(files.get(1).sourceCode()).contains("build(String id)", "void second()").doesNotContain("void first()");
    }

    @Test
    void loaiHelperMethodTrungSauTypeErasure() {
        String source1 = "package com.example; class UserServiceTest { "
                + "void build(java.util.List<String> values){} void first(){} }";
        String source2 = "package com.example; class UserServiceTest { "
                + "void build(java.util.List<Integer> values){} void second(){} }";

        var source = service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))).get(0).sourceCode();

        assertThat(countOf(source, "void build(")).isEqualTo(1);
        assertThat(source).contains("void second()");
    }

    @Test
    void coiVarargsVaArrayLaCungSignature() {
        String source1 = "package com.example; class UserServiceTest { "
                + "void build(String... values){} void first(){} }";
        String source2 = "package com.example; class UserServiceTest { "
                + "void build(String[] values){} void second(){} }";

        var source = service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))).get(0).sourceCode();

        assertThat(countOf(source, "void build(")).isEqualTo(1);
        assertThat(source).contains("void second()");
    }

    @Test
    void xoaTypeVariableKhiSoSanhSignature() {
        String source1 = "package com.example; class UserServiceTest { "
                + "<T> void convert(T value){} void first(){} }";
        String source2 = "package com.example; class UserServiceTest { "
                + "<U> void convert(U value){} void second(){} }";

        var source = service.mergeByClass(List.of(
                test(1L, "first", source1), test(2L, "second", source2))).get(0).sourceCode();

        assertThat(countOf(source, "void convert(")).isEqualTo(1);
        assertThat(source).contains("void second()");
    }

    @Test
    void archiveKemScriptTaoJacocoXmlMaKhongCanThemCauHinhJacocoVaoPom() throws IOException {
        var mergedFile = new com.greytest.dto.UnitTestFileDto(
                "src/test/java/com/example/UserServiceTest.java",
                "UserServiceTest",
                "com.example",
                1,
                List.of("TC-001"),
                "package com.example; class UserServiceTest {}");

        Map<String, String> entries = zipEntries(service.createCoverageArchive(List.of(mergedFile)));

        assertThat(entries).containsKeys(
                "src/test/java/com/example/UserServiceTest.java",
                "run-greytest-coverage.cmd",
                "run-greytest-coverage.sh",
                "README-GREYTEST.txt");
        assertThat(entries).doesNotContainKey("src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker");
        assertThat(entries.get("run-greytest-coverage.cmd"))
                .contains("jacoco-maven-plugin:0.8.15:prepare-agent")
                .contains("jacoco-maven-plugin:0.8.15:report")
                .contains("cd /d \"%~dp0\"", "call \"%MAVEN_COMMAND%\"", "%*")
                .contains("-Djacoco.propertyName=argLine")
                .contains("-DargLine=@{argLine} %GREYTEST_JVM_ARGS%")
                .contains("set \"GREYTEST_JVM_ARGS=-Djdk.attach.allowAttachSelf=true\"")
                // Java 8-20 từ chối khởi động với cờ này: chỉ thêm khi JVM nhận cờ.
                .contains("java -XX:+EnableDynamicAgentLoading -version >nul 2>&1")
                .contains("set \"GREYTEST_JVM_ARGS=!GREYTEST_JVM_ARGS! -XX:+EnableDynamicAgentLoading\"")
                .contains("Phát hiện module con của dự án Maven multi-module")
                .contains("clean test-compile")
                .contains("-DfailIfNoTests=true", "-DskipTests=false", "-Dmaven.test.skip=false", "-DreuseForks=true")
                .contains("src\\test\\java\\*.java", "target\\test-classes\\*.class")
                .contains("-Dtest=com.example.UserServiceTest")
                .contains("target\\site\\jacoco\\jacoco.xml", "build.gradle", "gradlew.bat", "jacocoTestReport");
        assertThat(entries.get("run-greytest-coverage.cmd"))
                .contains("--init-script", "--tests \"com.example.UserServiceTest\"")
                .contains("clean test --tests \"com.example.UserServiceTest\" jacocoTestReport")
                .contains("GREYTEST_JUNCTION_RUN", "New-Item -ItemType Junction")
                .contains("có dấu [ví dụ: mẫu, sửa], hãy dùng junction ASCII")
                .doesNotContain("có dấu (ví dụ: mẫu, sửa)", "co dau (vi du: mau, sua)");
        String cmdScript = entries.get("run-greytest-coverage.cmd");
        int junctionRedirectIndex = cmdScript.indexOf("Chuyển hướng thực thi qua Junction:");
        int parentPomInstallIndex = cmdScript.indexOf("Phát hiện module con của dự án Maven multi-module");
        assertThat(parentPomInstallIndex)
                .withFailMessage("Parent POM installation must happen after junction redirection, never before creating the junction")
                .isGreaterThan(junctionRedirectIndex);
        assertThat(entries.get("run-greytest-coverage.sh"))
                .contains("jacoco-maven-plugin:0.8.15:prepare-agent")
                .contains("-Djacoco.propertyName=argLine")
                .contains("-DargLine=@{argLine} ${GREYTEST_JVM_ARGS:-}")
                .contains("GREYTEST_JVM_ARGS=\"-Djdk.attach.allowAttachSelf=true\"")
                .contains("if java -XX:+EnableDynamicAgentLoading -version >/dev/null 2>&1; then")
                .contains("export GREYTEST_JVM_ARGS")
                .contains("src/test/java", "target/test-classes", "*.java", "*.class")
                .contains("-Dtest=com.example.UserServiceTest")
                .contains("-DfailIfNoTests=true", "build.gradle", "gradlew", "jacocoTestReport")
                .contains("clean test --tests \"com.example.UserServiceTest\" jacocoTestReport")
                .contains("target/site/jacoco/jacoco.xml");
        assertThat(entries.get("run-greytest-coverage.sh"))
                .contains("--init-script", "--tests \"com.example.UserServiceTest\"");
        // Test fail do BR khác source là kết quả hợp lệ: vẫn phải có coverage và phải báo rõ.
        for (String script : List.of("run-greytest-coverage.cmd", "run-greytest-coverage.sh")) {
            assertThat(entries.get(script)).contains("-Dmaven.test.failure.ignore=true", "surefire-reports", "test-results");
        }
        assertThat(entries.get("run-greytest-coverage.cmd")).contains("exit /b 3");
        assertThat(entries.get("run-greytest-coverage.sh")).contains("exit 3");
        assertThat(entries.get("greytest-jacoco.init.gradle")).contains("ignoreFailures = true");
        assertThat(entries.get("greytest-jacoco.init.gradle"))
                .contains("forkEvery = 1", "jacoco", "jacocoTestReport", "xml.required = true",
                        "reports/jacoco/test/jacocoTestReport.xml")
                .contains("allprojects { project ->", "project.plugins.withId('java')",
                        "project.apply plugin: 'jacoco'", "project.plugins.withId('jacoco')",
                        "project.tasks.named('jacocoTestReport')", "project.layout.buildDirectory.file");
        assertThat(entries.get("run-greytest-coverage.cmd"))
                .contains("set \"GT_JUNC_BASE=%TEMP%\\greytest-junctions\"")
                .contains("ERROR: Could not create temporary ASCII junction")
                .doesNotContainPattern("(?<!\\r)\\n")
                .doesNotContain("set \"GT_JUNC_BASE=%SystemDrive%\\tmp\"");
        assertThat(entries.get("README-GREYTEST.txt"))
                .contains("run-greytest-coverage.cmd", "src/test/java", "GREYTEST_JVM_ARGS")
                .doesNotContain("mock-maker-subclass");
        assertThat(entries.get("run-greytest-coverage.cmd"))
                .doesNotContain("(where pom.xml is located)");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void windowsScriptFindsWorkspaceMavenAndPreservesItThroughJunction(boolean unicode, @org.junit.jupiter.api.io.TempDir Path workspace) throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path module = workspace.resolve(unicode ? "mẫu kiểm thử" : "sample-module");
        Path bin = workspace.resolve(".tools/apache-maven-3.9.10/bin");
        Files.createDirectories(bin); Files.createDirectories(module.resolve("src/test/java"));
        var file = new com.greytest.dto.UnitTestFileDto("src/test/java/SampleTest.java", "SampleTest", "", 1,
                List.of("TC-001"), "class SampleTest {}");
        Files.writeString(module.resolve("src/test/java/SampleTest.java"), file.sourceCode());
        Files.writeString(module.resolve("pom.xml"), "<project/>");
        Files.writeString(module.resolve("run-greytest-coverage.cmd"), zipEntries(service.createCoverageArchive(List.of(file))).get("run-greytest-coverage.cmd"));
        Files.writeString(bin.resolve("mvn.cmd"), """
                @echo off
                echo FAKE_LOCAL_MAVEN junction=%GREYTEST_JUNCTION_RUN%
                if not exist target\\test-classes mkdir target\\test-classes
                echo compiled>target\\test-classes\\SampleTest.class
                if not exist target\\site\\jacoco mkdir target\\site\\jacoco
                echo report>target\\site\\jacoco\\jacoco.xml
                exit /b 0
                """);
        ProcessBuilder builder = new ProcessBuilder("cmd.exe", "/d", "/c", module.resolve("run-greytest-coverage.cmd").toString())
                .redirectErrorStream(true);
        builder.environment().remove("GREYTEST_JUNCTION_RUN");
        String systemRoot = System.getenv("SystemRoot");
        builder.environment().put("PATH", systemRoot + "\\System32;" + systemRoot + "\\System32\\WindowsPowerShell\\v1.0");
        // PATH chỉ còn công cụ hệ thống nên phải chỉ rõ JDK, không dựa vào JAVA_HOME của máy chạy test.
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        Process process = builder.start();
        try {
            assertThat(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.exitValue()).withFailMessage(output).isZero();
            assertThat(output).contains("FAKE_LOCAL_MAVEN", "SUCCESS").doesNotContain("Maven was not found", "was unexpected at this time");
            if (unicode) assertThat(output).contains("Junction", "junction=1");
            assertThat(module.resolve("target/site/jacoco/jacoco.xml")).exists();
            if (unicode) {
                Path junctions = Path.of(System.getenv("TEMP"), "greytest-junctions");
                assertThat(output).contains(junctions.toString());
                String junctionPath = output.lines().filter(line -> line.contains("Chuyển hướng thực thi qua Junction:"))
                        .findFirst().orElseThrow().split("\"")[1];
                assertThat(Path.of(junctionPath)).doesNotExist();
            }
        } finally { process.destroyForcibly(); }
    }

    @Test
    void windowsScriptStopsWhenTemporaryJunctionCannotBeCreated(
            @org.junit.jupiter.api.io.TempDir Path workspace) throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path module = Files.createDirectories(workspace.resolve("source mẫu"));
        Path unusableTemp = workspace.resolve("not-a-directory");
        Files.writeString(unusableTemp, "file blocks directory creation");
        var file = new com.greytest.dto.UnitTestFileDto("src/test/java/SampleTest.java", "SampleTest", "", 1,
                List.of("TC-001"), "class SampleTest {}");
        Files.writeString(module.resolve("run-greytest-coverage.cmd"),
                zipEntries(service.createCoverageArchive(List.of(file))).get("run-greytest-coverage.cmd"));
        ProcessBuilder builder = new ProcessBuilder("cmd.exe", "/d", "/c",
                module.resolve("run-greytest-coverage.cmd").toString()).redirectErrorStream(true);
        builder.environment().remove("GREYTEST_JUNCTION_RUN");
        builder.environment().put("TEMP", unusableTemp.toString());
        Process process = builder.start();
        try {
            assertThat(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.exitValue()).withFailMessage(output).isNotZero();
            assertThat(output).contains("ERROR: Could not create temporary ASCII junction")
                    .doesNotContain("Running Gradle", "Running tests", "No pom.xml");
        } finally { process.destroyForcibly(); }
    }

    @Test
    void archiveRemovesLeadingUtf8BomFromJavaSource() throws IOException {
        var file = new com.greytest.dto.UnitTestFileDto(
                "src/test/java/com/example/UserServiceTest.java",
                "UserServiceTest", "com.example", 1, List.of("TC-001"),
                "\uFEFFpackage com.example; class UserServiceTest {}\n");

        assertThat(zipEntries(service.createCoverageArchive(List.of(file)))
                .get("src/test/java/com/example/UserServiceTest.java"))
                .doesNotStartWith("\uFEFF");
    }

    @Test
    void archiveRongBiTuChoiDeKhongTaiZipChacChanChayThatBai() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.createCoverageArchive(List.of()))
                .isInstanceOf(com.greytest.exception.StorageException.class)
                .hasMessageContaining("Không có Unit Test để đóng gói");
    }

    @Test
    void windowsScriptKhongBiLoiParserKhiChayNgoaiModule() throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        var file = new com.greytest.dto.UnitTestFileDto(
                "src/test/java/UserServiceTest.java", "UserServiceTest", "", 1,
                List.of("TC-001"), "class UserServiceTest {}");
        Path script = Files.createTempFile("greytest-coverage-", ".cmd");
        Files.writeString(script, zipEntries(service.createCoverageArchive(List.of(file))).get("run-greytest-coverage.cmd"));

        Process process = new ProcessBuilder("cmd.exe", "/d", "/c", script.toString())
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(process.waitFor()).isEqualTo(1);
        assertThat(output).doesNotContain("was unexpected at this time");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void windowsScriptReportsGradleFailureWithoutBatchParserError(
            boolean unicode, @org.junit.jupiter.api.io.TempDir Path workspace) throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path module = Files.createDirectories(workspace.resolve(unicode ? "source mẫu" : "source"));
        var file = new com.greytest.dto.UnitTestFileDto(
                "src/test/java/UserServiceTest.java", "UserServiceTest", "", 1,
                List.of("TC-001"), "class UserServiceTest {}");
        Files.createDirectories(module.resolve("src/test/java"));
        Files.writeString(module.resolve("src/test/java/UserServiceTest.java"), file.sourceCode());
        Files.writeString(module.resolve("build.gradle"), "");
        Files.writeString(module.resolve("gradlew.bat"), "@echo off\r\nexit /b 1\r\n");
        Path script = module.resolve("run-greytest-coverage.cmd");
        Files.writeString(script, zipEntries(service.createCoverageArchive(List.of(file)))
                .get("run-greytest-coverage.cmd"));
        ProcessBuilder builder = new ProcessBuilder("cmd.exe", "/d", "/c", script.toString())
                .redirectErrorStream(true);
        builder.environment().remove("GREYTEST_JUNCTION_RUN");
        Process process = builder.start();
        try {
            assertThat(process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.exitValue()).isEqualTo(1);
            assertThat(output).contains("Gradle project or generated tests", "có dấu [ví dụ: mẫu, sửa]")
                    .doesNotContain("was unexpected at this time");
            if (unicode) {
                String junctionPath = output.lines().filter(line -> line.contains("Chuyển hướng thực thi qua Junction:"))
                        .findFirst().orElseThrow().split("\"")[1];
                assertThat(Path.of(junctionPath)).doesNotExist();
            }
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void archiveTuChoiDuongDanTestThoatKhoiThuMucChoPhep() {
        var mergedFile = new com.greytest.dto.UnitTestFileDto(
                "../OutsideTest.java", "OutsideTest", "", 1, List.of("TC-001"), "class OutsideTest {}");

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> service.createCoverageArchive(List.of(mergedFile)))
                .hasMessageContaining("Đường dẫn Unit Test không hợp lệ");
    }

    @Test
    void archiveGiuNguyenSourceThayViThayChuoiMockitoLamHongCode() throws IOException {
        String source = "import org.mockito.Matchers; class LegacyTest { "
                + "String text = \"org.mockito.Matchers\"; Object value = Matchers.any(); }";
        var file = new com.greytest.dto.UnitTestFileDto(
                "src/test/java/LegacyTest.java", "LegacyTest", "", 1, List.of("TC-001"), source);

        Map<String, String> entries = zipEntries(service.createCoverageArchive(List.of(file)));

        assertThat(entries.get("src/test/java/LegacyTest.java")).isEqualTo(source);
    }

    @Test
    void multiModuleSafeTestPathAndArchive() throws IOException {
        String source = "package com.example; public class SubServiceTest {}";
        var file = new com.greytest.dto.UnitTestFileDto(
                "sub-module/src/test/java/com/example/SubServiceTest.java",
                "SubServiceTest", "com.example", 1, List.of("TC-001"), source);

        Map<String, String> entries = zipEntries(service.createCoverageArchive(List.of(file)));
        assertThat(entries).containsKey("src/test/java/com/example/SubServiceTest.java");
    }

    @Test
    void ensureMockitoRunnerAutoAddsExtensionForJUnit5() {
        String testWithoutRunner = """
                package com.example;
                import org.junit.jupiter.api.Test;
                import org.mockito.Mock;
                public class ServiceTest {
                    @Mock
                    private Repo repo;
                    @Test
                    void testMethod() {}
                }
                """;
        String fixed = service.ensureMockitoRunner(testWithoutRunner);
        assertThat(fixed).contains("@ExtendWith(MockitoExtension.class)");
        assertThat(fixed).contains("import org.junit.jupiter.api.extension.ExtendWith;");
        assertThat(fixed).contains("import org.mockito.junit.jupiter.MockitoExtension;");
    }

    @Test
    void mergePreservesClassAnnotationsFromSubsequentTests() {
        String source1 = """
                package com.example;
                import org.junit.jupiter.api.Test;
                public class UserServiceTest {
                    @Test
                    void test1() {}
                }
                """;
        String source2 = """
                package com.example;
                import org.junit.jupiter.api.Test;
                import org.junit.jupiter.api.extension.ExtendWith;
                import org.mockito.Mock;
                import org.mockito.junit.jupiter.MockitoExtension;
                @ExtendWith(MockitoExtension.class)
                public class UserServiceTest {
                    @Mock
                    private Repo repo;
                    @Test
                    void test2() {}
                }
                """;

        var merged = service.mergeByClass(List.of(
                test(1L, "test1", source1),
                test(2L, "test2", source2)));

        assertThat(merged).hasSize(1);
        String code = merged.get(0).sourceCode();
        assertThat(code).contains("@ExtendWith(MockitoExtension.class)");
        assertThat(code).contains("import org.junit.jupiter.api.extension.ExtendWith;");
        assertThat(code).contains("import org.mockito.junit.jupiter.MockitoExtension;");
    }

    private Map<String, String> zipEntries(byte[] archive) throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        try (var input = new ZipInputStream(new ByteArrayInputStream(archive), StandardCharsets.UTF_8)) {
            java.util.zip.ZipEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                entries.put(entry.getName(), new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }

    private int countOf(String text, String token) {
        return text.split(java.util.regex.Pattern.quote(token), -1).length - 1;
    }

    @Test
    void exportedTestFilesCarryNoSourceMarkerWhileTheManifestKeepsTheCheck() throws Exception {
        String hash = "a".repeat(64);
        String path = java.util.Base64.getEncoder().encodeToString("src/main/java/demo/Kept.java".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var file = new com.greytest.dto.UnitTestFileDto("src/test/java/demo/KeptTest.java", "KeptTest", "demo", 1, List.of("TC-001"),
                "// GREYTEST_SOURCE_V1 " + hash + " " + path + "\npackage demo; class KeptTest { @org.junit.jupiter.api.Test void run() { } }");
        var names = new java.util.HashMap<String, String>();
        try (var zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(new UnitTestFileService().createCoverageArchive(List.of(file))))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) names.put(entry.getName(), new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
        assertThat(names.get("src/test/java/demo/KeptTest.java")).doesNotContain("GREYTEST_SOURCE").contains("class KeptTest");
        assertThat(names.get("greytest-source-version.txt")).contains(hash, path);
        assertThat(names.get("run-greytest-coverage.cmd")).contains("GreyTestSourceCheck");
    }

    @Test
    void listsSkippedCasesInTheirOwnArchiveFileOnlyWhenThereAreAny() throws Exception {
        var file = new com.greytest.dto.UnitTestFileDto("src/test/java/demo/KeptTest.java", "KeptTest", "demo", 1, List.of("TC-001"),
                "package demo; class KeptTest { @org.junit.jupiter.api.Test void run() { } }");
        var service = new UnitTestFileService();
        var names = new java.util.HashMap<String, String>();
        try (var zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(
                service.createCoverageArchive(List.of(file), null, List.of("TC-002: stub is never used"))))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) names.put(entry.getName(), new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
        assertThat(names).containsKey("src/test/java/demo/KeptTest.java");
        assertThat(names.get("GREYTEST-SKIPPED-CASES.txt")).contains("TC-002: stub is never used");

        try (var zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(service.createCoverageArchive(List.of(file), null, List.of())))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) assertThat(entry.getName()).isNotEqualTo("GREYTEST-SKIPPED-CASES.txt");
        }
    }

    @Test
    void installsMultiModuleDependenciesWithParentPomFallback() throws Exception {
        var file = new com.greytest.dto.UnitTestFileDto(
                "src/test/java/demo/UserServiceTest.java", "UserServiceTest", "demo", 1, List.of("TC-001"),
                "package demo; class UserServiceTest { @org.junit.jupiter.api.Test void run() { } }");
        Map<String, String> entries = zipEntries(new UnitTestFileService().createCoverageArchive(List.of(file)));

        assertThat(entries.get("run-greytest-coverage.cmd"))
                .contains("-pl \"!GT_MODULE_NAME!\" -am -DskipTests -Dmaven.test.skip=true install %*")
                .contains("-N install -DskipTests %*");
        assertThat(entries.get("run-greytest-coverage.sh"))
                .contains("-pl \"$module_name\" -am -DskipTests -Dmaven.test.skip=true install \"$@\"")
                .contains("run_maven -N install -DskipTests \"$@\"");
    }

    @org.junit.jupiter.params.provider.CsvSource({"false,false,0", "true,false,0", "true,true,1"})
    @org.junit.jupiter.params.ParameterizedTest
    void unixMultiModuleInstallsDependenciesAndFallsBackToParentPom(boolean plFails, boolean parentFails, int expectedExit,
            @org.junit.jupiter.api.io.TempDir Path workspace) throws Exception {
        Path shell = Path.of(System.getProperty("os.name").startsWith("Windows")
                ? "C:/Program Files/Git/bin/bash.exe" : "/bin/sh");
        Assumptions.assumeTrue(Files.isRegularFile(shell));
        Path module = workspace.resolve("orders");
        Files.createDirectories(module);
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        Files.writeString(module.resolve("pom.xml"), "<project/>");
        Files.createDirectories(workspace.resolve(".mvn/wrapper"));
        Files.writeString(workspace.resolve(".mvn/wrapper/maven-wrapper.properties"), "");
        var file = new com.greytest.dto.UnitTestFileDto("src/test/java/demo/OrderTest.java", "OrderTest", "demo", 1,
                List.of("TC-1"), "package demo; class OrderTest { @org.junit.jupiter.api.Test void run() {} }");
        for (var entry : zipEntries(service.createCoverageArchive(List.of(file))).entrySet()) {
            Path target = module.resolve(entry.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, entry.getValue());
        }
        Files.writeString(workspace.resolve("mvnw"), """
                [ "$1" = "-v" ] && exit 0
                printf '%%s\\n' "$*" >> "%s/maven-calls.txt"
                if [ "$1" = "-pl" ]; then
                  [ "%s" != "true" ] || exit 1
                  exit 0
                fi
                if [ "$1" = "-N" ]; then
                  [ "%s" != "true" ] || exit 1
                  exit 0
                fi
                if [ "$1" = "test-compile" ] || [ "$1" = "clean" ]; then
                  mkdir -p target/test-classes && touch target/test-classes/OrderTest.class
                  exit 0
                fi
                mkdir -p target/site/jacoco && echo '<report/>' > target/site/jacoco/jacoco.xml
                """.formatted(workspace.toString().replace('\\', '/'), plFails, parentFails));
        Process run = new ProcessBuilder(shell.toString(), "run-greytest-coverage.sh", "-B", "-ntp")
                .directory(module.toFile()).redirectErrorStream(true).start();
        assertThat(run.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(run.exitValue()).isEqualTo(expectedExit);
        List<String> calls = Files.readAllLines(workspace.resolve("maven-calls.txt"));
        assertThat(calls.get(0)).isEqualTo("-pl orders -am -DskipTests -Dmaven.test.skip=true install -B -ntp");
        if (plFails) {
            assertThat(calls.get(1)).isEqualTo("-N install -DskipTests -B -ntp");
        } else {
            assertThat(calls).noneMatch(line -> line.startsWith("-N "));
        }
    }
}
