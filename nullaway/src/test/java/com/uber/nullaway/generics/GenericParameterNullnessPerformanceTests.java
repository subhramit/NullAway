package com.uber.nullaway.generics;

import static com.google.common.truth.Truth.assertWithMessage;
import static com.google.errorprone.BugPattern.SeverityLevel.SUGGESTION;
import static com.google.errorprone.matchers.Description.NO_MATCH;

import com.google.errorprone.BugPattern;
import com.google.errorprone.CompilationTestHelper;
import com.google.errorprone.VisitorState;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.matchers.Description;
import com.google.errorprone.util.ASTHelpers;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.util.TreePath;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.uber.nullaway.NullAway;
import com.uber.nullaway.Nullness;
import com.uber.nullaway.handlers.Handler;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.Test;

/** Counts receiver member resolution when generic parameter checking reaches its fallback. */
public class GenericParameterNullnessPerformanceTests {

  @Test
  public void classTypeVariableFallbackReusesResolvedMemberType() {
    CompilationTestHelper.newInstance(ParameterWorkChecker.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            class Test {
              static class Box<T> {
                <U> void accept(T first, T second, U witness) {}
              }
              void alreadyResolvedReceiver(Box<String> receiver) {
                // BUG: Diagnostic contains: memberType calls per parameter/check: 1
                receiver.<Integer>accept("first", "second", 1);
              }
              void inferredMethodTypeArgument(Box<String> receiver) {
                // BUG: Diagnostic contains: memberType calls per parameter/check: 1
                receiver.accept("first", "second", 1);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void nestedReturnInferenceResolvesOuterCall() {
    CompilationTestHelper.newInstance(NestedReturnChecker.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static <T extends @Nullable Object> T id(T value) { return value; }
              static <U extends @Nullable Object> U outer(U value) { return value; }
              void run() {
                // BUG: Diagnostic contains: outer inference model invoked
                outer(id("value"));
              }
            }
            """)
        .doTest();
  }

  @BugPattern(
      summary = "Checks nested return inference selects the outer call",
      severity = SUGGESTION)
  public static final class NestedReturnChecker extends BugChecker
      implements BugChecker.MethodInvocationTreeMatcher {

    /** Starts at the inner call with empty caches and verifies inference models its outer call. */
    @Override
    public Description matchMethodInvocation(MethodInvocationTree tree, VisitorState state) {
      Symbol.MethodSymbol method = ASTHelpers.getSymbol(tree);
      if (method == null || !method.getSimpleName().contentEquals("id")) {
        return NO_MATCH;
      }
      MethodInvocationTree outerTree =
          (MethodInvocationTree) state.getPath().getParentPath().getLeaf();
      Symbol.MethodSymbol outer = ASTHelpers.getSymbol(outerTree);
      assertWithMessage("outer fixture call")
          .that(outer.getSimpleName().toString())
          .isEqualTo("outer");
      List<Symbol.MethodSymbol> modeledDeclarations = new ArrayList<>();
      Handler handler =
          new Handler() {
            // Records the declaration selected for inference, without changing its type.
            @Override
            public Type.MethodType onOverrideMethodType(
                Symbol.MethodSymbol declaration,
                Type.MethodType type,
                VisitorState modelState,
                @Nullable MethodInvocationTree invocation) {
              modeledDeclarations.add(declaration);
              return type;
            }
          };
      NullAway analysis = new NullAway(state.errorProneOptions().getFlags());
      GenericsChecks checks = new GenericsChecks(analysis, analysis.getConfig(), handler);
      checks.getGenericReturnNullnessAtInvocation(method, tree, state.getPath(), state, false);
      assertWithMessage("nested inference must model the outer declaration")
          .that(modeledDeclarations)
          .contains(outer);
      return buildDescription(tree).setMessage("outer inference model invoked").build();
    }
  }

  @BugPattern(summary = "Checks generic parameter member-resolution work", severity = SUGGESTION)
  public static final class ParameterWorkChecker extends BugChecker
      implements BugChecker.MethodInvocationTreeMatcher {

    /** Checks each class-supplied parameter twice without including receiver preparation. */
    @Override
    public Description matchMethodInvocation(MethodInvocationTree tree, VisitorState state) {
      Symbol.MethodSymbol method = ASTHelpers.getSymbol(tree);
      if (method == null || !method.getSimpleName().contentEquals("accept")) {
        return NO_MATCH;
      }
      var receiverTree = ((MemberSelectTree) tree.getMethodSelect()).getExpression();
      Symbol receiverSymbol = ASTHelpers.getSymbol(receiverTree);
      Type originalReceiverType = receiverSymbol.type;
      CountingClassType receiver =
          new CountingClassType((Type.ClassType) originalReceiverType, method);
      NullAway analysis = new NullAway(state.errorProneOptions().getFlags());
      AtomicInteger modelCalls = new AtomicInteger();
      AtomicInteger inferenceModelCalls = new AtomicInteger();
      Handler handler =
          new Handler() {
            // Verifies receiver substitution before inference and Integer substitution afterward.
            @Override
            public Type.MethodType onOverrideMethodType(
                Symbol.MethodSymbol declaration,
                Type.MethodType type,
                VisitorState modelState,
                @Nullable MethodInvocationTree invocation) {
              assertWithMessage("modeled declaration").that(declaration).isSameInstanceAs(method);
              assertWithMessage("modeled invocation").that(invocation).isSameInstanceAs(tree);
              for (int parameter = 0; parameter < 2; parameter++) {
                assertWithMessage("class substitution for parameter %s", parameter)
                    .that(type.argtypes.get(parameter).tsym)
                    .isSameInstanceAs(modelState.getSymtab().stringType.tsym);
              }
              if (type.argtypes.get(2) instanceof Type.TypeVar variable) {
                inferenceModelCalls.incrementAndGet();
                assertWithMessage("only inferred calls prepare inference")
                    .that(tree.getTypeArguments())
                    .isEmpty();
                assertWithMessage("inference keeps the method type variable open")
                    .that(variable.tsym)
                    .isSameInstanceAs(method.getTypeParameters().get(0));
              } else {
                modelCalls.incrementAndGet();
                assertWithMessage("explicit or inferred method substitution")
                    .that(type.argtypes.get(2).tsym.getQualifiedName().toString())
                    .isEqualTo("java.lang.Integer");
              }
              return type;
            }
          };
      GenericsChecks checks = new GenericsChecks(analysis, analysis.getConfig(), handler);
      receiverSymbol.type = receiver;
      try {
        assertWithMessage("already resolved receiver")
            .that(
                checks.getTreeType(
                    receiverTree,
                    state.withPath(
                        new TreePath(
                            new TreePath(state.getPath(), tree.getMethodSelect()), receiverTree))))
            .isSameInstanceAs(receiver);
        for (int check = 0; check < 2; check++) {
          for (int parameter = 0; parameter < 2; parameter++) {
            receiver.memberTypeCalls = 0;
            int previousModelCalls = modelCalls.get();
            assertWithMessage("non-null substitution must reach the fallback")
                .that(
                    checks.getGenericParameterNullnessAtInvocation(parameter, method, tree, state))
                .isEqualTo(Nullness.NONNULL);
            assertWithMessage("model calls for parameter %s, check %s", parameter, check)
                .that(modelCalls.get() - previousModelCalls)
                .isEqualTo(1);
            assertWithMessage("memberType calls for parameter %s, check %s", parameter, check)
                .that(receiver.memberTypeCalls)
                .isEqualTo(1);
            assertWithMessage("inference is prepared once and reused by later parameter checks")
                .that(inferenceModelCalls.get())
                .isEqualTo(tree.getTypeArguments().isEmpty() ? 1 : 0);
          }
        }
      } finally {
        receiverSymbol.type = originalReceiverType;
      }
      return buildDescription(tree).setMessage("memberType calls per parameter/check: 1").build();
    }
  }

  /** Counts javac memberType dispatches, not raw-type checks or supertype projections. */
  private static final class CountingClassType extends Type.ClassType {
    private final Symbol.MethodSymbol method;
    private int memberTypeCalls;

    CountingClassType(Type.ClassType original, Symbol.MethodSymbol method) {
      super(original.getEnclosingType(), original.getTypeArguments(), original.tsym);
      this.method = method;
    }

    /** Only memberType passes the selected method; asSuper passes its owner class instead. */
    @Override
    @SuppressWarnings("ReferenceEquality") // Count only dispatches for this method symbol.
    public <R, S> R accept(Type.Visitor<R, S> visitor, S argument) {
      if (argument == method) {
        memberTypeCalls++;
      }
      return super.accept(visitor, argument);
    }
  }
}
