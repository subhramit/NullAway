package com.uber.nullaway.generics;

import static com.google.common.truth.Truth.assertThat;
import static com.google.errorprone.BugPattern.SeverityLevel.SUGGESTION;
import static com.google.errorprone.matchers.Description.NO_MATCH;

import com.google.errorprone.BugPattern;
import com.google.errorprone.CompilationTestHelper;
import com.google.errorprone.VisitorState;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.matchers.Description;
import com.google.errorprone.util.ASTHelpers;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.uber.nullaway.generics.ConstraintSolver.InferenceVariable;
import com.uber.nullaway.generics.ConstraintSolver.Solution;
import java.lang.reflect.InvocationTargetException;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.lang.model.element.Element;
import org.junit.Test;

/** Checks diagnostic candidates and certified substitutions at each inference site. */
public class InferenceWithTypesSiteTests {
  @Test
  public void candidateStatusAndSiteScopes() {
    CompilationTestHelper.newInstance(SiteMapsChecker.class, getClass())
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.Nullable;
            class Test {
              static <T, U, V> void mixed(String t, List<@Nullable String> u, Integer v) {}
              static <T, U, V> void complete(String t, List<@Nullable String> u, Integer v) {}
              static <T, U, V> void allPartial(String t, List<@Nullable String> u, Integer v) {}
              static <T, U, V> void perSite(String t, List<@Nullable String> u, Integer v) {}
            }
            """)
        .doTest();
  }

  /** Reads the private result API without constraining how its site index is represented. */
  @BugPattern(summary = "Checks per-site inference candidate status", severity = SUGGESTION)
  public static final class SiteMapsChecker extends BugChecker
      implements BugChecker.MethodTreeMatcher {
    /** Reports assertion failures without preventing checks of subsequent fixture methods. */
    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      Symbol.MethodSymbol method = ASTHelpers.getSymbol(tree);
      if (method == null || method.getTypeParameters().size() != 3) {
        return NO_MATCH;
      }
      try {
        checkSiteMaps(tree, method);
        return NO_MATCH;
      } catch (AssertionError failed) {
        return buildDescription(tree)
            .setMessage(tree.getName() + ": " + failed.getMessage())
            .build();
      }
    }

    /** Keeps candidates intact while varying certification independently at each site. */
    private static void checkSiteMaps(MethodTree tree, Symbol.MethodSymbol method) {
      Element t = method.getTypeParameters().get(0);
      Element u = method.getTypeParameters().get(1);
      Element v = method.getTypeParameters().get(2);
      Type tType = method.getParameters().get(0).type;
      Type uType = method.getParameters().get(1).type;
      Type vType = method.getParameters().get(2).type;
      InferenceVariable tVariable = new InferenceVariable(t, tree);
      InferenceVariable uVariable = new InferenceVariable(u, tree);
      InferenceVariable vVariable = new InferenceVariable(v, tree);
      Map<InferenceVariable, Type> candidates = new LinkedHashMap<>();
      candidates.put(tVariable, tType);
      candidates.put(uVariable, uType);
      candidates.put(vVariable, vType);
      Set<InferenceVariable> incomplete = Set.of(uVariable);
      Set<InferenceVariable> inconsistent = Set.of(vVariable);
      Map<Element, Type> expectedFull = Map.of(t, tType);
      switch (tree.getName().toString()) {
        case "complete" -> {
          incomplete = Set.of();
          inconsistent = Set.of();
          expectedFull = Map.of(t, tType, u, uType, v, vType);
        }
        case "allPartial" -> {
          incomplete = Set.of(tVariable, uVariable);
          inconsistent = Set.of(tVariable, vVariable);
          expectedFull = Map.of();
        }
        case "perSite" -> {
          Tree secondSite = Objects.requireNonNull(tree.getBody());
          InferenceVariable secondT = new InferenceVariable(t, secondSite);
          InferenceVariable secondU = new InferenceVariable(u, secondSite);
          InferenceVariable secondV = new InferenceVariable(v, secondSite);
          candidates.put(secondT, vType);
          candidates.put(secondU, tType);
          candidates.put(secondV, uType);
          incomplete = Set.of(uVariable, secondV);
          inconsistent = Set.of(vVariable, secondT);
        }
        default -> assertThat(tree.getName().toString()).isEqualTo("mixed");
      }
      Object result = newResult(new Solution(candidates, incomplete, inconsistent));
      assertSite(result, tree, Map.of(t, tType, u, uType, v, vType), expectedFull);
      if (tree.getName().contentEquals("perSite")) {
        assertSite(
            result,
            Objects.requireNonNull(tree.getBody()),
            Map.of(t, vType, u, tType, v, uType),
            Map.of(u, tType));
        // Looking up another site must not change this site's candidates or certification.
        assertSite(result, tree, Map.of(t, tType, u, uType, v, vType), expectedFull);
      }
      assertSite(result, Objects.requireNonNull(tree.getReturnType()), Map.of(), Map.of());
    }

    /** Checks exact membership and that neither getter rebuilds the compiler's candidate types. */
    private static void assertSite(
        Object result,
        Tree site,
        Map<Element, Type> expectedCandidates,
        Map<Element, Type> expectedFull) {
      Map<Element, Type> diagnostic = siteMap(result, "typeVarNullabilityForSite", site);
      Map<Element, Type> full = siteMap(result, "fullTypesForSite", site);
      assertThat(diagnostic).containsExactlyEntriesIn(expectedCandidates);
      assertThat(full).containsExactlyEntriesIn(expectedFull);
      expectedCandidates.forEach(
          (variable, type) -> assertThat(diagnostic.get(variable)).isSameInstanceAs(type));
      expectedFull.forEach(
          (variable, type) -> assertThat(full.get(variable)).isSameInstanceAs(type));
    }

    /** Constructs the private inference result without a production-only testing API. */
    private static Object newResult(Solution solution) {
      try {
        Class<?> resultClass =
            Class.forName("com.uber.nullaway.generics.GenericsChecks$InferenceWithTypes");
        var constructor = resultClass.getDeclaredConstructor(Solution.class, IdentityHashMap.class);
        constructor.setAccessible(true);
        return constructor.newInstance(solution, new IdentityHashMap<>());
      } catch (InvocationTargetException failure) {
        if (failure.getCause() instanceof Error error) {
          throw error;
        }
        throw new AssertionError("Inference result construction failed", failure.getCause());
      } catch (ReflectiveOperationException failure) {
        throw new LinkageError("Cannot construct private inference result", failure);
      }
    }

    /** Calls only the stable private getters, leaving the index implementation unconstrained. */
    @SuppressWarnings("unchecked")
    private static Map<Element, Type> siteMap(Object result, String name, Tree site) {
      try {
        var getter = result.getClass().getDeclaredMethod(name, Tree.class);
        getter.setAccessible(true);
        return (Map<Element, Type>) getter.invoke(result, site);
      } catch (InvocationTargetException failure) {
        if (failure.getCause() instanceof Error error) {
          throw error;
        }
        throw new AssertionError("Inference result getter " + name + " failed", failure.getCause());
      } catch (ReflectiveOperationException failure) {
        throw new LinkageError("Cannot invoke inference result getter " + name, failure);
      }
    }
  }
}
