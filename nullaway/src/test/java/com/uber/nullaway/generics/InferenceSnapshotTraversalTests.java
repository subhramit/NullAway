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
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.ListBuffer;
import com.uber.nullaway.NullAway;
import com.uber.nullaway.handlers.Handler;
import java.util.IdentityHashMap;
import java.util.Map;
import org.junit.Test;

/** Counts bound reads during snapshot validation without changing compiler-owned types. */
public class InferenceSnapshotTraversalTests {
  private static final int LEVELS = 12;

  @Test
  public void sharedBoundsAndCyclesAreVisitedOnceWithoutHidingPendingSymbols() {
    StringBuilder source = new StringBuilder("class Test {\n  static class Pair<A, B> {}\n");
    source.append("  // BUG: Diagnostic contains: Checks snapshot traversal\n  <");
    for (int i = 0; i < LEVELS; i++) {
      source.append("T").append(i).append(" extends Pair<T").append(i + 1);
      source.append(", T").append(i + 1).append(">, ");
    }
    source.append("T").append(LEVELS).append("> void sharedBoundChain(T0 value) {}\n");
    source.append(
        """
          // BUG: Diagnostic contains: Checks snapshot traversal
          <T extends Pair<T, T>> void recursiveCycle(T value) {}
          // BUG: Diagnostic contains: Checks snapshot traversal
          <T extends Pair<T, T>> void pendingAfterCycle(T value) {}
        }
        """);
    CompilationTestHelper.newInstance(SnapshotTraversalChecker.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                java.util.List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines("Test.java", source.toString())
        .doTest();
  }

  /** Exercises the private predicate on detached, identity-shared javac bound graphs. */
  @BugPattern(summary = "Checks snapshot traversal", severity = SUGGESTION)
  public static final class SnapshotTraversalChecker extends BugChecker
      implements BugChecker.MethodTreeMatcher {

    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      String name = tree.getName().toString();
      if (!name.equals("sharedBoundChain")
          && !name.equals("recursiveCycle")
          && !name.equals("pendingAfterCycle")) {
        return NO_MATCH;
      }
      Symbol.MethodSymbol method = ASTHelpers.getSymbol(tree);
      NullAway analysis = new NullAway(state.errorProneOptions().getFlags());
      GenericsChecks checks = new GenericsChecks(analysis, analysis.getConfig(), new Handler() {});
      IdentityHashMap<Type, Type> copies = new IdentityHashMap<>();
      Type root = detach(method.getParameters().head.type, copies);
      boolean pending = name.equals("pendingAfterCycle");
      if (pending) {
        ConstraintSolver solver = new ConstraintSolverImpl(analysis.getConfig(), state, analysis);
        Type.TypeVar fresh =
            solver
                .registerInferenceVariables(tree, method.getTypeParameters(), Map.of())
                .get(method.getTypeParameters().head);
        assertThat(method.getTypeParameters()).doesNotContain(fresh.tsym);
        Type.ClassType pair = (Type.ClassType) method.getTypeParameters().head.type.getUpperBound();
        // The false cyclic branch must not hide the pending symbol in the following branch.
        root = new Type.ClassType(pair.getEnclosingType(), List.of(root, fresh), pair.tsym);
      }
      IdentityHashMap<Type, Boolean> seen = new IdentityHashMap<>();
      assertThat(containsPending(checks, root, seen)).isEqualTo(pending);
      int variables = 0;
      for (Type copy : copies.values()) {
        if (copy instanceof CountingTypeVar variable) {
          assertThat(variable.upperBoundReads).isEqualTo(1);
          assertThat(seen).containsKey(variable);
          variables++;
        }
      }
      assertThat(variables).isEqualTo(name.equals("sharedBoundChain") ? LEVELS + 1 : 1);
      return describeMatch(tree);
    }

    /** Copies only fixture bounds, preserving duplicate Pair arguments and recursive identities. */
    private static Type detach(Type type, IdentityHashMap<Type, Type> copies) {
      Type existing = copies.get(type);
      if (existing != null) {
        return existing;
      }
      if (type instanceof Type.TypeVar variable) {
        CountingTypeVar copy = new CountingTypeVar(variable);
        copies.put(type, copy);
        copy.setUpperBound(detach(variable.getUpperBound(), copies));
        return copy;
      }
      if (type instanceof Type.ClassType clazz && clazz.getTypeArguments().nonEmpty()) {
        ListBuffer<Type> arguments = new ListBuffer<>();
        for (Type argument : clazz.getTypeArguments()) {
          arguments.append(detach(argument, copies));
        }
        List<Type> sharedArguments = arguments.toList();
        assertThat(sharedArguments.head).isSameInstanceAs(sharedArguments.tail.head);
        Type copy = new Type.ClassType(clazz.getEnclosingType(), sharedArguments, clazz.tsym);
        copies.put(type, copy);
        return copy;
      }
      return type;
    }

    /** Invokes the production predicate without exposing a testing API. */
    private static boolean containsPending(
        GenericsChecks checks, Type type, IdentityHashMap<Type, Boolean> seen) {
      try {
        var method =
            GenericsChecks.class.getDeclaredMethod(
                "containsPendingInferenceVariables", Type.class, IdentityHashMap.class);
        method.setAccessible(true);
        return (boolean) method.invoke(checks, type, seen);
      } catch (ReflectiveOperationException failure) {
        throw new LinkageError("Snapshot traversal failed", failure);
      }
    }
  }

  /** Fails immediately on repeated expansion, rather than waiting for exponential work. */
  private static final class CountingTypeVar extends Type.TypeVar {
    private int upperBoundReads;

    private CountingTypeVar(Type.TypeVar original) {
      super(original.tsym, original.getUpperBound(), original.lower);
    }

    @Override
    public Type getUpperBound() {
      assertThat(++upperBoundReads).isEqualTo(1);
      return super.getUpperBound();
    }
  }
}
