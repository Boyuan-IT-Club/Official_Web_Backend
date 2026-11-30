package club.boyuan.official;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.apache.ibatis.annotations.Mapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LayerBoundaryTest {
    @Test
    void persistenceAndHttpFollowTheKnownDependencyBaseline() throws IOException {
        JavaClasses app = new ClassFileImporter().withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("club.boyuan.official");
        Set<String> actual = new TreeSet<>();
        for (JavaClass type : app) {
            if (type.getPackageName().startsWith("club.boyuan.official.persistence.")) {
                type.getDirectDependenciesFromSelf().stream()
                        .filter(d -> d.getTargetClass().getPackageName().startsWith("club.boyuan.official.domain."))
                        .filter(d -> d.getTargetClass().getPackageName().contains(".dto"))
                        .map(d -> d.getDescription().replaceFirst(" in \\(.*:[0-9]+\\)$", ""))
                        .forEach(actual::add);
            }
            if (!AnnotatedElementUtils.hasAnnotation(type.reflect(), Controller.class)) continue;
            if (!type.getPackageName().startsWith("club.boyuan.official.web.")
                    && !type.getName().equals("club.boyuan.official.domain.interview.snapshot.EvaluationSnapshotController")) {
                actual.add("HTTP outside web: " + type.getName());
            }
            type.getDirectDependenciesFromSelf().stream().map(d -> d.getTargetClass())
                    .filter(LayerBoundaryTest::isStorageDependency)
                    .forEach(t -> actual.add(type.getName() + " uses " + t.getName()));
            if (AnnotatedElementUtils.hasAnnotation(type.reflect(), Transactional.class)) {
                actual.add("@Transactional " + type.getName());
            }
            for (var method : type.getMethods()) {
                if (AnnotatedElementUtils.hasAnnotation(method.reflect(), Transactional.class)) {
                    actual.add("@Transactional " + method.getFullName());
                }
            }
            type.getDirectDependenciesFromSelf().stream().map(d -> d.getTargetClass())
                    .filter(t -> t.isAssignableTo(PlatformTransactionManager.class)
                            || t.isAssignableTo(TransactionOperations.class))
                    .forEach(t -> actual.add(type.getName() + " uses " + t.getName()));
        }

        Set<String> expected = new TreeSet<>(Files.readAllLines(
                ReactorSources.ROOT.resolve("official-start/src/test/resources/contracts/layer-boundaries.txt")));
        assertEquals(expected, actual, () -> {
            Set<String> added = new TreeSet<>(actual);
            added.removeAll(expected);
            Set<String> removed = new TreeSet<>(expected);
            removed.removeAll(actual);
            return "New violations:\n" + String.join("\n", added)
                    + "\nRemove resolved entries from the baseline:\n" + String.join("\n", removed);
        });
    }

    private static boolean isStorageDependency(JavaClass target) {
        String name = target.getName();
        return name.startsWith("club.boyuan.official.persistence.mapper.")
                || name.startsWith("club.boyuan.official.persistence.repository.")
                || target.isAnnotatedWith(Mapper.class)
                || target.isAnnotatedWith(Repository.class)
                || target.isAssignableTo(JdbcOperations.class)
                || target.isAssignableTo(NamedParameterJdbcOperations.class)
                || target.isAssignableTo(JdbcClient.class);
    }
}
