package com.uber.nullaway.generics;

import static com.google.common.truth.Truth.assertWithMessage;
import static com.google.errorprone.BugPattern.SeverityLevel.SUGGESTION;
import static com.google.errorprone.matchers.Description.NO_MATCH;

import com.google.common.collect.ImmutableSet;
import com.google.errorprone.BugPattern;
import com.google.errorprone.CompilationTestHelper;
import com.google.errorprone.VisitorState;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.matchers.Description;
import com.google.errorprone.scanner.ScannerSupplier;
import com.google.errorprone.util.ASTHelpers;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Tree;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.util.ListBuffer;
import com.uber.nullaway.LibraryModels.PolyNullLocation;
import com.uber.nullaway.NullAway;
import com.uber.nullaway.Nullness;
import com.uber.nullaway.handlers.Handler;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.Test;

/** Constructor models must receive the declaration selected by the ordinary checking path. */
public class ConstructorDeclarationModelTests {
  /** Creates an isolated checker that asserts the declaration and model used for each call. */
  private CompilationTestHelper makeTestHelper() {
    return CompilationTestHelper.newInstance(
            ScannerSupplier.fromBugCheckerClasses(DeclarationChecker.class), getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")));
  }

  @Test
  public void nonGenericConstructorModelsUseDeclaration() {
    makeTestHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Modeled { Modeled(List<Object> values) {} }
              static class Plain { Plain(List<Object> values) {} }
              void ordinary(List<@Nullable Object> values) { new Modeled(values); }
              void anonymous(List<@Nullable Object> values) { new Modeled(values) {}; }
              void ordinaryModelStillChecksNestedTypes(List<Object> values) {
                // BUG: Diagnostic contains: source has Object where target requires @Nullable Object
                new Modeled(values);
              }
              void anonymousModelStillChecksNestedTypes(List<Object> values) {
                // BUG: Diagnostic contains: source has Object where target requires @Nullable Object
                new Modeled(values) {};
              }
              void unmodeledConstructorIsUnchanged(List<Object> values) { new Plain(values); }
            }
            """)
        .doTest();
  }

  @Test
  public void explicitGenericConstructorModelsUseDeclaration() {
    makeTestHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class ModeledGeneric {
                <T> ModeledGeneric(T first, List<Object> values) {}
              }
              static class Plain {
                <T> Plain(T first, List<Object> values) {}
              }
              void ordinaryExplicitWitness(List<@Nullable Object> values) {
                new <String> ModeledGeneric("value", values);
              }
              void anonymousExplicitWitness(List<@Nullable Object> values) {
                new <String> ModeledGeneric("value", values) {};
              }
              void ordinaryModelStillChecksNestedTypes(List<Object> values) {
                // BUG: Diagnostic contains: source has Object where target requires @Nullable Object
                new <String> ModeledGeneric("value", values);
              }
              void anonymousModelStillChecksNestedTypes(List<Object> values) {
                // BUG: Diagnostic contains: source has Object where target requires @Nullable Object
                new <String> ModeledGeneric("value", values) {};
              }
              void ordinaryUnmodeledConstructor(List<Object> values) {
                new <String> Plain("value", values);
              }
              void anonymousUnmodeledConstructor(List<Object> values) {
                new <String> Plain("value", values) {};
              }
            }
            """)
        .doTest();
  }

  @Test
  public void genericMethodModelsUseOwnSymbolAndInvocation() {
    makeTestHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            class Test {
              static <T> T echo(T value) { return value; }
              void explicitTypeArguments() { Test.<Object>echo("value"); }
              void inferredTypeArguments() { echo("value"); }
            }
            """)
        .doTest();
  }

  @Test
  public void genericMethodModelsThroughRawSubclass() {
    makeTestHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            @SuppressWarnings("rawtypes")
            class Test {
              static class Box<T> {
                <U> U echo(U value) { return value; }
              }
              static class RawSubclass extends Box {
                void implicitReceiver() { echo("value"); }
              }
              void qualifiedReceiver(RawSubclass receiver) { receiver.echo("value"); }
            }
            """)
        .doTest();
  }

  /** Creates a full NullAway checker for diagnostic regressions, without the recording handler. */
  private CompilationTestHelper makeNullAwayTestHelper() {
    return CompilationTestHelper.newInstance(NullAway.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")));
  }

  @Test
  public void explicitNullableMethodTypeArgumentThroughRawOwner() {
    makeNullAwayTestHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            @SuppressWarnings("rawtypes")
            class Test {
              static class Box<T> {
                <U extends @Nullable Object> void accept(U value) {}
              }
              static class RawSubclass extends Box {
                void implicitReceiver() { this.<@Nullable String>accept(null); }
              }
              void qualifiedReceiver(RawSubclass receiver) {
                receiver.<@Nullable String>accept(null);
              }
              void directlyRawReceiver(Box receiver) {
                receiver.<@Nullable String>accept(null);
              }
              void typedNullableControl(Box<String> receiver) {
                receiver.<@Nullable String>accept(null);
              }
              void typedNonnullControl(Box<String> receiver) {
                // BUG: Diagnostic contains: passing @Nullable parameter
                receiver.<String>accept(null);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void explicitGenericConstructorNestedMismatchKnownGap2193() {
    makeNullAwayTestHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Foo { <T> Foo(T value) {} }
              static <T> void accept(T value) {}
              void ordinaryConstructor(List<Object> values) {
                // TODO(#2193): Explicit constructor type arguments should expose the nested mismatch.
                new <List<@Nullable Object>> Foo(values);
              }
              void anonymousConstructor(List<Object> values) {
                // TODO(#2193): The anonymous constructor also misses the nested mismatch.
                new <List<@Nullable Object>> Foo(values) {};
              }
              void explicitMethodControl(List<Object> values) {
                // BUG: Diagnostic contains: incompatible
                Test.<List<@Nullable Object>>accept(values);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void genericConstructorParameterModelsUseDeclaration() {
    makeTestHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            class Test {
              static class ModeledScalar {
                <T> ModeledScalar(T modeled, Object unchanged) {}
              }
              static class PlainScalar {
                <T> PlainScalar(T first, Object second) {}
              }
              void ordinaryInferredTypeArguments() {
                new ModeledScalar("value", "control");
              }
              void anonymousInferredTypeArguments() {
                new ModeledScalar("value", "control") {};
              }
              void ordinaryExplicitTypeArguments() {
                new <String> ModeledScalar("value", "control");
              }
              void anonymousExplicitTypeArguments() {
                new <String> ModeledScalar("value", "control") {};
              }
              void ordinaryUnmodeledInferredTypeArguments() {
                new PlainScalar("value", "control");
              }
              void anonymousUnmodeledInferredTypeArguments() {
                new PlainScalar("value", "control") {};
              }
              void ordinaryUnmodeledExplicitTypeArguments() {
                new <String> PlainScalar("value", "control");
              }
              void anonymousUnmodeledExplicitTypeArguments() {
                new <String> PlainScalar("value", "control") {};
              }
            }
            """)
        .doTest();
  }

  /**
   * Invokes checking with an independent declaration; the name also enables NullAway's ordinary
   * compatibility descriptions in this isolated checker.
   */
  @SuppressWarnings("BugPatternNaming") // Internal compatibility reports use NullAway's name.
  @BugPattern(
      name = "NullAway",
      summary = "Checks constructor model symbol identity",
      severity = SUGGESTION)
  public static final class DeclarationChecker extends BugChecker
      implements BugChecker.NewClassTreeMatcher, BugChecker.MethodInvocationTreeMatcher {
    /** Checks declaration identity and the application of nested or scalar parameter models. */
    @Override
    public Description matchNewClass(NewClassTree tree, VisitorState state) {
      Type ownerType = ASTHelpers.getType(tree.getIdentifier());
      if (ownerType == null
          || !(ownerType.tsym instanceof Symbol.ClassSymbol owner)
          || !(owner.getSimpleName().toString().startsWith("Modeled")
              || owner.getSimpleName().toString().startsWith("Plain"))) {
        return NO_MATCH;
      }
      Symbol.MethodSymbol declaration = null;
      for (Symbol member : owner.members().getSymbols()) {
        if (member instanceof Symbol.MethodSymbol method && method.isConstructor()) {
          assertWithMessage("%s", state.getSourceForNode(tree)).that(declaration).isNull();
          declaration = method;
        }
      }
      assertWithMessage("%s", state.getSourceForNode(tree)).that(declaration).isNotNull();
      if (tree.getClassBody() != null) {
        assertWithMessage("%s", state.getSourceForNode(tree))
            .that(ASTHelpers.getSymbol(tree))
            .isNotSameInstanceAs(declaration);
      } else {
        assertWithMessage("%s", state.getSourceForNode(tree))
            .that(ASTHelpers.getSymbol(tree))
            .isSameInstanceAs(declaration);
      }
      NullAway analysis = new NullAway(state.errorProneOptions().getFlags());
      RecordingHandler handler = new RecordingHandler(declaration, null, tree);
      GenericsChecks checks = new GenericsChecks(analysis, analysis.getConfig(), handler);
      if (owner.getSimpleName().toString().endsWith("Scalar")) {
        assertWithMessage("%s", state.getSourceForNode(tree))
            .that(checks.getGenericParameterNullnessAtInvocation(0, declaration, tree, state))
            .isEqualTo(
                owner.getSimpleName().contentEquals("ModeledScalar")
                    ? Nullness.NULLABLE
                    : Nullness.NONNULL);
        assertWithMessage("%s", state.getSourceForNode(tree))
            .that(checks.getGenericParameterNullnessAtInvocation(1, declaration, tree, state))
            .isEqualTo(Nullness.NONNULL);
      } else {
        checks.compareGenericTypeParameterNullabilityForCall(declaration, tree, state);
      }
      assertWithMessage("%s", state.getSourceForNode(tree)).that(handler.calls).isGreaterThan(0);
      return NO_MATCH;
    }

    /** Generic method models use the method's own symbol and invocation. */
    @Override
    public Description matchMethodInvocation(MethodInvocationTree tree, VisitorState state) {
      Symbol.MethodSymbol method = ASTHelpers.getSymbol(tree);
      if (method == null || !method.getSimpleName().contentEquals("echo")) {
        return NO_MATCH;
      }
      NullAway analysis = new NullAway(state.errorProneOptions().getFlags());
      RecordingHandler handler = new RecordingHandler(method, tree, tree);
      GenericsChecks checks = new GenericsChecks(analysis, analysis.getConfig(), handler);
      assertWithMessage("%s", state.getSourceForNode(tree))
          .that(checks.getGenericParameterNullnessAtInvocation(0, method, tree, state))
          .isEqualTo(Nullness.NONNULL);
      assertWithMessage("%s", state.getSourceForNode(tree))
          .that(
              checks.getGenericReturnNullnessAtInvocation(
                  method, tree, state.getPath(), state, false))
          .isEqualTo(Nullness.NULLABLE);
      assertWithMessage("%s", state.getSourceForNode(tree)).that(handler.calls).isGreaterThan(0);
      return NO_MATCH;
    }
  }

  /** Fails on a forwarding symbol even when its erased parameter types happen to match. */
  private static final class RecordingHandler implements Handler {
    private final Symbol.MethodSymbol expected;
    private final @Nullable MethodInvocationTree expectedInvocation;
    private final Tree tree;
    private int calls;

    RecordingHandler(
        Symbol.MethodSymbol expected,
        @Nullable MethodInvocationTree expectedInvocation,
        Tree tree) {
      this.expected = expected;
      this.expectedInvocation = expectedInvocation;
      this.tree = tree;
    }

    /** Records identity before returning a declaration-keyed model used by actual checking. */
    @Override
    public Type.MethodType onOverrideMethodType(
        Symbol.MethodSymbol method,
        Type.MethodType type,
        VisitorState state,
        @Nullable MethodInvocationTree invocation) {
      calls++;
      assertWithMessage("%s", state.getSourceForNode(tree)).that(method).isSameInstanceAs(expected);
      assertWithMessage("%s", state.getSourceForNode(tree))
          .that(invocation)
          .isSameInstanceAs(expectedInvocation);
      if (!method.isConstructor()) {
        assertWithMessage("%s", state.getSourceForNode(tree)).that(invocation).isNotNull();
        return new Type.MethodType(
            type.argtypes,
            TypeSubstitutionUtils.typeWithAnnot(
                type.restype, GenericsChecks.getSyntheticNullableAnnotType(state)),
            type.thrown,
            type.tsym);
      }
      assertWithMessage("%s", state.getSourceForNode(tree)).that(invocation).isNull();
      if (!method.owner.getSimpleName().toString().startsWith("Modeled")) {
        return type;
      }
      if (method.owner.getSimpleName().contentEquals("ModeledScalar")) {
        return new Type.MethodType(
            type.argtypes.tail.prepend(
                TypeSubstitutionUtils.typeWithAnnot(
                    type.argtypes.head, GenericsChecks.getSyntheticNullableAnnotType(state))),
            type.restype,
            type.thrown,
            type.tsym);
      }
      ListBuffer<Type> parameters = new ListBuffer<>();
      for (Type parameter : type.argtypes) {
        if (parameter instanceof Type.ClassType clazz && !clazz.getTypeArguments().isEmpty()) {
          Type argument =
              TypeSubstitutionUtils.typeWithAnnot(
                  clazz.getTypeArguments().head,
                  GenericsChecks.getSyntheticNullableAnnotType(state));
          parameter =
              TypeMetadataBuilder.TYPE_METADATA_BUILDER.createClassType(
                  clazz, clazz.getEnclosingType(), com.sun.tools.javac.util.List.of(argument));
        }
        parameters.append(parameter);
      }
      return new Type.MethodType(parameters.toList(), type.restype, type.thrown, type.tsym);
    }

    /** NewClass checking must never consult invocation-only polymorphic-nullness models. */
    @Override
    public ImmutableSet<PolyNullLocation> onGetPolyNullLocations(
        Symbol.MethodSymbol method, VisitorState state) {
      assertWithMessage("%s", state.getSourceForNode(tree)).that(method.isConstructor()).isFalse();
      return ImmutableSet.of();
    }
  }
}
