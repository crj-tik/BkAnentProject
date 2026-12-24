"""核实两套 Spring Boot 制品的入口、类、配置与依赖，给隔离 JVM 建立类路径。"""
from pathlib import Path
import re
import zipfile

COMMON = "common-1.0.0-SNAPSHOT.jar"
RAG = "rag-service-1.0.0-SNAPSHOT.jar"
TEST_LIB = re.compile(r"(?:h2|spring-test|junit-jupiter-api|junit-platform-commons|apiguardian-api|opentest4j|"
                      r"mockito-core|byte-buddy(?:-agent)?|objenesis|hamcrest|assertj-core)-[0-9][\w.-]*\.jar")


def check(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def match_files(jar, prefix, classes):
    entries = {name[len(prefix):]: name for name in jar.namelist()
               if name.startswith(prefix) and not name.endswith("/")
               and name != "META-INF/MANIFEST.MF" and not name.startswith("META-INF/maven/")}
    expected = {p.relative_to(classes).as_posix(): p for p in classes.rglob("*") if p.is_file()}
    check(entries and entries.keys() == expected.keys(), "CLASS_SET_DRIFT")
    for name, file in expected.items():
        check(jar.read(entries[name]) == file.read_bytes(), "CLASS_BYTES_DRIFT")


def inspect(jar):
    names = jar.namelist()
    check(len(names) == len(set(names)), "DUPLICATE_JAR_ENTRY")
    manifest = jar.read("META-INF/MANIFEST.MF").decode().splitlines()
    check("Start-Class: com.bkanent.rag.RagApplication" in manifest
          and "Main-Class: org.springframework.boot.loader.launch.JarLauncher" in manifest
          and "BOOT-INF/classes/com/bkanent/rag/RagApplication.class" in names
          and "BOOT-INF/classes/application.yml" in names, "INVALID_RAG_JAR")
    indexed = jar.read("BOOT-INF/classpath.idx").decode().splitlines()
    check(all(re.fullmatch(r'- "BOOT-INF/lib/[^/\\"]+\.jar"', line) for line in indexed), "BAD_LIBRARY_PATH")
    libs = [line[3:-1] for line in indexed]
    check(len(libs) == len(set(libs)) and "BOOT-INF/lib/" + COMMON in libs
          and set(libs) == {name for name in names if name.startswith("BOOT-INF/lib/") and not name.endswith("/")},
          "LIBRARY_SET_DRIFT")
    return libs


def classpath(artifact, root, stage, surefire):
    # 编译目录用于逐字节核实。执行时生产类和运行库必须从本轮保留的制品加载。
    target = root / "rag-service/target"
    classes = stage / "BOOT-INF/classes"
    with zipfile.ZipFile(artifact) as jar:
        libs = inspect(jar)
        match_files(jar, "BOOT-INF/classes/", target / "classes")
        for name in jar.namelist():
            if name in libs or name.startswith("BOOT-INF/classes/"):
                jar.extract(name, stage)
    with zipfile.ZipFile(stage / "BOOT-INF/lib" / COMMON) as common:
        check(len(common.namelist()) == len(set(common.namelist())), "DUPLICATE_COMMON_ENTRY")
        match_files(common, "", root / "common/target/classes")
    paths = [str(classes), *(str(stage / lib) for lib in libs)]
    # 仅补测试类和随测试引入的依赖，不回落到松散生产目录或另一份 common。
    packaged = {Path(lib).name for lib in libs}
    for item in surefire:
        # Surefire 可能保留尾部分隔符。空项会让 JVM 引入当前目录。
        if not item:
            continue
        path = Path(item)
        if path == target / "classes" or path.name in packaged:
            continue
        if path == target / "test-classes" or (path.is_file() and TEST_LIB.fullmatch(path.name)):
            paths.append(item)
    check(str(target / "test-classes") in paths, "TEST_CLASSES_MISSING")
    return paths
