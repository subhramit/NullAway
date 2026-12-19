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
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.uber.nullaway.NullAway;
import com.uber.nullaway.Nullness;
import com.uber.nullaway.handlers.Handler;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.Test;

/** Checks that joint inference publishes modeled qualifiers for nested functional arguments. */
public class FunctionalArgumentCacheTests {
  @Test
  public void nestedMapperCachesModeledInputRatherThanJavacAnnotations() {
    CompilationTestHelper.newInstance(FunctionalCacheChecker.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import com.uber.lib.unannotated.PolyNullMethods;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static <T extends @Nullable Object> T id(T value) { return value; }
              static <T extends @Nullable Object> T root(T value) { return value; }
              void nullableInput(@Nullable Object nullableSeed) {
                root(PolyNullMethods.withMapper(nullableSeed, id(value -> "ok")));
              }
              void nonNullInput(Object nonNullSeed) {
                root(PolyNullMethods.withMapper(nonNullSeed, id(value -> "ok")));
              }
              static String render(@Nullable Object value) { return "ok"; }
              void nullableReferenceInput(@Nullable Object nullableSeed) {
                root(PolyNullMethods.withMapper(nullableSeed, id(Test::render)));
              }
              void nonNullReferenceInput(Object nonNullSeed) {
                root(PolyNullMethods.withMapper(nonNullSeed, id(Test::render)));
              }
            }
            """)
        .doTest();
  }

  @Test
  public void functionalArgumentCachingReusesRootSignature() {
    CompilationTestHelper.newInstance(RootSignatureReuseChecker.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import java.util.function.Supplier;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static <T extends @Nullable Object> T root(Supplier<T> supplier) {
                return supplier.get();
              }
              void supplierInput() {
                root(() -> "ok");
              }
            }
            """)
        .doTest();
  }

  /** Queries inference without running NullAway's invocation, method, or lambda callbacks. */
  @SuppressWarnings("BugPatternNaming") // Inference diagnostics retain NullAway's name.
  @BugPattern(
      name = "NullAway",
      summary = "Checks functional argument caching",
      severity = SUGGESTION)
  public static final class FunctionalCacheChecker extends BugChecker
      implements BugChecker.CompilationUnitTreeMatcher, BugChecker.MethodInvocationTreeMatcher {
    private @Nullable NullAway analysis;

    /** Initializes dataflow and the default library-model handlers without scanning the unit. */
    @Override
    public Description matchCompilationUnit(CompilationUnitTree tree, VisitorState state) {
      NullAway initializedAnalysis = new NullAway(state.errorProneOptions().getFlags());
      analysis = initializedAnalysis;
      return initializedAnalysis.matchCompilationUnit(tree, state);
    }

    /** Queries only the outer generic call so nested callbacks cannot populate functional types. */
    @Override
    public Description matchMethodInvocation(MethodInvocationTree tree, VisitorState state) {
      if (!ASTHelpers.getSymbol(tree).getSimpleName().contentEquals("root")) {
        return NO_MATCH;
      }
      try {
        checkCachedFunctionalArgument(tree, state, Objects.requireNonNull(analysis));
        return NO_MATCH;
      } catch (AssertionError failed) {
        return buildDescription(tree).setMessage("root: " + failed.getMessage()).build();
      }
    }

    /** Requires a model-only qualifier change while preserving javac's nominal Function type. */
    private static void checkCachedFunctionalArgument(
        MethodInvocationTree root, VisitorState state, NullAway analysis) {
      MethodInvocationTree modeledCall = (MethodInvocationTree) root.getArguments().get(0);
      assertThat(ASTHelpers.getSymbol(modeledCall).getSimpleName().toString())
          .isEqualTo("withMapper");
      MethodInvocationTree nestedId = (MethodInvocationTree) modeledCall.getArguments().get(1);
      assertThat(ASTHelpers.getSymbol(nestedId).getSimpleName().toString()).isEqualTo("id");
      ExpressionTree argument = nestedId.getArguments().get(0);
      assertThat(
              argument instanceof LambdaExpressionTree || argument instanceof MemberReferenceTree)
          .isTrue();
      if (argument instanceof MemberReferenceTree reference) {
        assertThat(
                GenericsUtils.isAnnotatedAsNullable(
                    ASTHelpers.getSymbol(reference).getParameters().get(0).type,
                    analysis.getConfig()))
            .isTrue();
      }
      String seedName =
          ASTHelpers.getSymbol(modeledCall.getArguments().get(0)).getSimpleName().toString();
      assertThat(seedName).isAnyOf("nullableSeed", "nonNullSeed");
      boolean nullableInput = seedName.equals("nullableSeed");
      GenericsChecks checks = analysis.getGenericsChecks();
      Type javacType = Objects.requireNonNull(ASTHelpers.getType(argument));
      assertThat(javacType.getTypeArguments()).hasSize(2);
      assertThat(
              GenericsUtils.isAnnotatedAsNullable(
                  javacType.getTypeArguments().get(0), analysis.getConfig()))
          .isFalse();
      assertThat(checks.getPolyExpressionType(argument)).isSameInstanceAs(javacType);

      assertThat(
              checks.getGenericReturnNullnessAtInvocation(
                  ASTHelpers.getSymbol(root), root, state.getPath(), state, false))
          .isEqualTo(Nullness.NONNULL);
      Type cachedType = Objects.requireNonNull(checks.getPolyExpressionType(argument));
      if (nullableInput) {
        // A fallback to javac would lose the model's nullable mapper input.
        assertThat(cachedType).isNotSameInstanceAs(javacType);
      }
      assertThat(state.getTypes().isSameType(cachedType, javacType)).isTrue();
      assertThat(cachedType.tsym).isSameInstanceAs(javacType.tsym);
      assertThat(cachedType.getTypeArguments()).hasSize(2);
      Type input = cachedType.getTypeArguments().get(0);
      Type output = cachedType.getTypeArguments().get(1);
      assertThat(input.tsym).isSameInstanceAs(state.getSymtab().objectType.tsym);
      assertThat(output.tsym).isSameInstanceAs(state.getSymtab().stringType.tsym);
      assertThat(GenericsUtils.isAnnotatedAsNullable(input, analysis.getConfig()))
          .isEqualTo(nullableInput);
      assertThat(GenericsUtils.isAnnotatedAsNullable(output, analysis.getConfig())).isFalse();
      assertThat(ASTHelpers.getType(argument)).isSameInstanceAs(javacType);
      assertThat(
              GenericsUtils.isAnnotatedAsNullable(
                  javacType.getTypeArguments().get(0), analysis.getConfig()))
          .isFalse();

      // Reusing the root's inference result must leave the published functional type available.
      checks.getGenericReturnNullnessAtInvocation(
          ASTHelpers.getSymbol(root), root, state.getPath(), state, false);
      assertThat(checks.getPolyExpressionType(argument)).isSameInstanceAs(cachedType);
    }
  }

  /** Counts unresolved root modeling independently of ordinary substituted call-site queries. */
  @SuppressWarnings("BugPatternNaming") // Inference diagnostics retain NullAway's name.
  @BugPattern(name = "NullAway", summary = "Checks root signature reuse", severity = SUGGESTION)
  public static final class RootSignatureReuseChecker extends BugChecker
      implements BugChecker.CompilationUnitTreeMatcher, BugChecker.MethodInvocationTreeMatcher {
    private @Nullable NullAway analysis;

    /** Initializes dataflow before querying inference with a separate, model-free handler. */
    @Override
    public Description matchCompilationUnit(CompilationUnitTree tree, VisitorState state) {
      NullAway initializedAnalysis = new NullAway(state.errorProneOptions().getFlags());
      analysis = initializedAnalysis;
      return initializedAnalysis.matchCompilationUnit(tree, state);
    }

    /** Reports failed reuse assertions without aborting the compiler's remaining checks. */
    @Override
    public Description matchMethodInvocation(MethodInvocationTree tree, VisitorState state) {
      if (!ASTHelpers.getSymbol(tree).getSimpleName().contentEquals("root")) {
        return NO_MATCH;
      }
      try {
        checkRootSignatureReuse(tree, state, Objects.requireNonNull(analysis));
        return NO_MATCH;
      } catch (AssertionError failed) {
        return buildDescription(tree).setMessage("root: " + failed.getMessage()).build();
      }
    }

    /** Requires one unresolved signature model through initial solving and functional caching. */
    private static void checkRootSignatureReuse(
        MethodInvocationTree root, VisitorState state, NullAway analysis) {
      AtomicInteger unresolvedSignatures = new AtomicInteger();
      Handler handler =
          new Handler() {
            // Exclude ordinary call-site modeling after type arguments have been substituted.
            @Override
            public Type.MethodType onOverrideMethodType(
                Symbol.MethodSymbol method,
                Type.MethodType methodType,
                VisitorState state,
                @Nullable MethodInvocationTree invocation) {
              if (method.getSimpleName().contentEquals("root")
                  && methodType.getReturnType() instanceof Type.TypeVar) {
                unresolvedSignatures.incrementAndGet();
              }
              return methodType;
            }
          };
      GenericsChecks checks = new GenericsChecks(analysis, analysis.getConfig(), handler);
      LambdaExpressionTree lambda = (LambdaExpressionTree) root.getArguments().get(0);
      Type javacType = Objects.requireNonNull(ASTHelpers.getType(lambda));
      assertThat(checks.getPolyExpressionType(lambda)).isSameInstanceAs(javacType);
      assertThat(
              checks.getGenericReturnNullnessAtInvocation(
                  ASTHelpers.getSymbol(root), root, state.getPath(), state, false))
          .isEqualTo(Nullness.NONNULL);
      assertThat(unresolvedSignatures.get()).isEqualTo(1);
      Type cachedType = Objects.requireNonNull(checks.getPolyExpressionType(lambda));
      assertThat(state.getTypes().isSameType(cachedType, javacType)).isTrue();
      assertThat(cachedType.getTypeArguments()).hasSize(1);
      assertThat(cachedType.getTypeArguments().get(0).tsym)
          .isSameInstanceAs(state.getSymtab().stringType.tsym);

      assertThat(
              checks.getGenericReturnNullnessAtInvocation(
                  ASTHelpers.getSymbol(root), root, state.getPath(), state, false))
          .isEqualTo(Nullness.NONNULL);
      assertThat(unresolvedSignatures.get()).isEqualTo(1);
      assertThat(checks.getPolyExpressionType(lambda)).isSameInstanceAs(cachedType);
    }
  }
}
