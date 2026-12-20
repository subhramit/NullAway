package com.uber.nullaway.generics;

import com.google.errorprone.VisitorState;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.code.Type.ArrayType;
import com.sun.tools.javac.code.Type.CapturedType;
import com.sun.tools.javac.code.Type.ClassType;
import com.sun.tools.javac.code.Type.ForAll;
import com.sun.tools.javac.code.Type.MethodType;
import com.sun.tools.javac.code.Type.TypeVar;
import com.sun.tools.javac.code.Type.WildcardType;
import com.sun.tools.javac.code.Types;
import com.uber.nullaway.Config;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.lang.model.element.Element;
import javax.lang.model.type.TypeVariable;
import org.jspecify.annotations.Nullable;

/** Recovers javac-inferred type arguments by matching type structure, ignoring nullness. */
final class JavacInstantiations {

  private JavacInstantiations() {}

  /**
   * Matches {@code declaration} against {@code attributed}, recovering javac's inferred types only
   * for variables in {@code vars}.
   *
   * <p>For calls, the declaration should be the receiver-substituted executable type and the
   * attributed type should be the invocation's method-select type (or attributed constructor
   * signature). Class instantiations can instead be recovered by matching the constructed class's
   * declaration against its attributed constructed type. For anonymous classes, the inputs must
   * describe the constructed superclass or interface, not the anonymous class.
   *
   * <p>Returned types retain javac's metadata, but their annotations are provisional, not nullness
   * evidence. Repeated occurrences must have the same nominal shape, ignoring annotations;
   * conflicting variables are omitted.
   *
   * <p>Also omits variables with no occurrences or an occurrence whose corresponding attributed
   * type is missing or still contains a requested variable. A variable omitted at one occurrence
   * stays omitted even if a later occurrence agrees with an earlier match. Does not use declaration
   * bounds to fill missing entries or traverse fixed type-variable bounds.
   *
   * @param declaration the declaration type, with receiver type arguments substituted for calls
   * @param attributed javac's attributed type for the same call or constructed class
   * @param vars the type-variable elements whose instantiations should be recovered; other type
   *     variables are treated as fixed
   * @param state the visitor state
   * @param config the NullAway config
   * @return a possibly partial map from only the requested variables to consistent instantiations
   */
  static Map<Element, Type> inferInstantiations(
      Type declaration,
      Type attributed,
      List<? extends Element> vars,
      VisitorState state,
      Config config) {
    Matcher matcher = new Matcher(vars, state.getTypes(), config);
    matcher.match(declaration, attributed);
    return matcher.instantiations;
  }

  /**
   * Returns whether a variable occurs in the executable shape itself, excluding declaration bounds.
   * A variable mentioned only in a peer's bound has no observable attributed occurrence to match.
   */
  static boolean containsVariable(Type type, Element variable, VisitorState state, Config config) {
    Matcher matcher = new Matcher(List.of(variable), state.getTypes(), config);
    Set<Element> occurrences = new LinkedHashSet<>();
    matcher.collectVariables(type, occurrences, Collections.newSetFromMap(new IdentityHashMap<>()));
    return !occurrences.isEmpty();
  }

  /** Matches syntactic type positions, deliberately not traversing type-variable bounds. */
  private static final class Matcher
      extends Types.DefaultTypeVisitor<@Nullable Void, @Nullable Type> {
    /** Type-variable elements whose instantiations are being inferred; all others stay fixed. */
    private final Set<Element> variables;

    private final Types types;
    private final Config config;

    /** Maps inference targets to their consistent javac-inferred types found so far. */
    private final Map<Element, Type> instantiations = new LinkedHashMap<>();

    private final Set<Element> rejected = new LinkedHashSet<>();

    /**
     * Maps each declaration type to attributed types already matched against it, all by identity.
     */
    private final IdentityHashMap<Type, Set<Type>> seen = new IdentityHashMap<>();

    private Matcher(List<? extends Element> vars, Types types, Config config) {
      this.variables = new LinkedHashSet<>(vars);
      this.types = types;
      this.config = config;
    }

    /** Traverses corresponding shapes, never replacing a fixed variable with its bound. */
    private void match(@Nullable Type declaration, @Nullable Type attributed) {
      if (declaration == null || attributed == null) {
        if (declaration
            != null) { // mutant: equivalent RemoveConditionalMutator_EQUAL_IF -- collectVariables
          // ignores null
          rejectVariables(declaration);
        }
        return;
      }
      if (!markPairVisited(seen, declaration, attributed)) {
        return;
      }
      if (attributed instanceof ForAll quantified) {
        match(declaration, quantified.qtype);
        return;
      }
      declaration.accept(this, attributed);
    }

    /** Ignores leaf types and other types with no syntactic variable occurrences. */
    @Override
    public @Nullable Void visitType(Type declaration, @Nullable Type attributed) {
      return null;
    }

    /** Matches a quantified declaration's executable type without visiting its variable bounds. */
    @Override
    public @Nullable Void visitForAll(Type.ForAll declaration, @Nullable Type attributed) {
      match(declaration.qtype, attributed);
      return null;
    }

    /**
     * Matches the wildcard that produced a capture, not bounds synthesized by capture conversion or
     * the capture symbol itself.
     */
    @Override
    public @Nullable Void visitCapturedType(
        Type.CapturedType declaration, @Nullable Type attributed) {
      match(declaration.wildcard, attributed);
      return null;
    }

    /** Records a requested variable unless any of its occurrences has rejected it. */
    @Override
    public @Nullable Void visitTypeVar(Type.TypeVar declaration, @Nullable Type attributed) {
      Element symbol = variableSymbol(declaration);
      if (variables.contains(symbol)) {
        if (attributed == null) {
          reject(symbol);
        } else {
          record(symbol, attributed);
        }
      }
      return null;
    }

    /** Matches parameter, return, and thrown types in their original order. */
    @Override
    public @Nullable Void visitMethodType(Type.MethodType declaration, @Nullable Type attributed) {
      Type.MethodType actual = attributed instanceof Type.MethodType m ? m : null;
      matchLists(declaration.argtypes, actual == null ? List.of() : actual.argtypes);
      match(declaration.restype, actual == null ? null : actual.restype);
      matchLists(declaration.thrown, actual == null ? List.of() : actual.thrown);
      return null;
    }

    /** Matches array components, rejecting their variables if the attributed array is missing. */
    @Override
    public @Nullable Void visitArrayType(Type.ArrayType declaration, @Nullable Type attributed) {
      match(declaration.elemtype, attributed instanceof Type.ArrayType a ? a.elemtype : null);
      return null;
    }

    /**
     * Aligns an attributed class to the declaration before matching enclosing types and arguments.
     */
    @Override
    public @Nullable Void visitClassType(Type.ClassType declaration, @Nullable Type attributed) {
      Type aligned = attributed;
      if (attributed instanceof ClassType actual
          && !declaration.tsym.equals(actual.tsym)
          && declaration.tsym instanceof Symbol.ClassSymbol symbol) {
        aligned = TypeSubstitutionUtils.asSuper(types, actual, symbol, config);
      }
      Type.ClassType actual =
          aligned instanceof ClassType c && declaration.tsym.equals(c.tsym) && !c.isRaw()
              ? c
              : null;
      match(declaration.getEnclosingType(), actual == null ? null : actual.getEnclosingType());
      matchLists(
          declaration.getTypeArguments(), actual == null ? List.of() : actual.getTypeArguments());
      return null;
    }

    /**
     * Matches explicit wildcard bounds, including original captures and concrete adapted bounds.
     */
    @Override
    public @Nullable Void visitWildcardType(
        Type.WildcardType declaration, @Nullable Type attributed) {
      if (attributed instanceof CapturedType capture) {
        match(declaration, capture.wildcard);
      } else if (!declaration.isUnbound()) {
        if (attributed instanceof WildcardType actual) {
          match(declaration.type, declaration.kind == actual.kind ? actual.type : null);
        } else {
          // A fixed type variable must remain symbolic, not be replaced by its upper bound.
          match(declaration.type, attributed instanceof TypeVar ? null : attributed);
        }
      }
      return null;
    }

    /** Rejects all variables in a list when its length differs from the attributed list's. */
    private void matchLists(List<Type> declaration, List<Type> attributed) {
      boolean sameSize = declaration.size() == attributed.size();
      for (int i = 0; i < declaration.size(); i++) {
        match(declaration.get(i), sameSize ? attributed.get(i) : null);
      }
    }

    /**
     * Records attributed evidence unless it is unresolved or conflicts with an earlier occurrence.
     */
    private void record(Element variable, Type attributed) {
      if (rejected.contains(variable)) {
        return;
      }
      Set<Element> unresolved = new LinkedHashSet<>();
      collectVariables(attributed, unresolved, Collections.newSetFromMap(new IdentityHashMap<>()));
      if (!unresolved.isEmpty()) {
        reject(variable);
        return;
      }
      Type previous = instantiations.get(variable);
      if (previous == null) {
        instantiations.put(variable, attributed);
      } else if (!sameShape(previous, attributed, new IdentityHashMap<>())) {
        reject(variable);
      }
    }

    /** Permanently removes all listed variables occurring in a mismatched declaration subtree. */
    private void rejectVariables(Type declaration) {
      Set<Element> affected = new LinkedHashSet<>();
      collectVariables(declaration, affected, Collections.newSetFromMap(new IdentityHashMap<>()));
      for (Element variable : affected) {
        reject(variable);
      }
    }

    /** Removes an inconsistent variable so that later occurrences cannot reinstate it. */
    private void reject(Element variable) {
      rejected.add(variable);
      instantiations.remove(variable);
    }

    /**
     * Adds occurrences of the inference targets in {@code type} to {@code result}. Does not
     * traverse type-variable bounds.
     */
    private void collectVariables(@Nullable Type type, Set<Element> result, Set<Type> visited) {
      if (type == null || !visited.add(type)) {
        return;
      }
      if (type instanceof CapturedType capture) {
        collectVariables(capture.wildcard, result, visited);
      } else if (type instanceof TypeVar variable) {
        Element symbol = variableSymbol(variable);
        if (variables.contains(symbol)) {
          result.add(symbol);
        }
      } else if (type instanceof ForAll quantified) {
        collectVariables(quantified.qtype, result, visited);
      } else if (type instanceof MethodType method) {
        for (Type parameter : method.getParameterTypes()) {
          collectVariables(parameter, result, visited);
        }
        collectVariables(method.getReturnType(), result, visited);
        for (Type thrown : method.getThrownTypes()) {
          collectVariables(thrown, result, visited);
        }
      } else if (type instanceof ArrayType array) {
        collectVariables(array.elemtype, result, visited);
      } else if (type instanceof WildcardType wildcard) {
        if (!wildcard.isUnbound()) {
          collectVariables(wildcard.type, result, visited);
        }
      } else if (type instanceof ClassType clazz) {
        collectVariables(clazz.getEnclosingType(), result, visited);
        for (Type argument : clazz.getTypeArguments()) {
          collectVariables(argument, result, visited);
        }
      }
    }

    /** Compares exact nominal shapes, without subtype alignment or annotation comparisons. */
    private boolean sameShape(Type left, Type right, Map<Type, Set<Type>> compared) {
      if (!markPairVisited(compared, left, right)) {
        return true;
      }
      if (left instanceof CapturedType || right instanceof CapturedType) {
        // Distinct captures cannot be equated just because their bounds happen to agree.
        return left instanceof CapturedType
            && right instanceof CapturedType
            && variableSymbol((TypeVar) left).equals(variableSymbol((TypeVar) right));
      }
      if (left instanceof TypeVar || right instanceof TypeVar) {
        return left instanceof TypeVar leftVariable
            && right instanceof TypeVar rightVariable
            && variableSymbol(leftVariable).equals(variableSymbol(rightVariable));
      }
      if (left instanceof WildcardType || right instanceof WildcardType) {
        return left instanceof WildcardType leftWildcard
            && right instanceof WildcardType rightWildcard
            && leftWildcard.kind == rightWildcard.kind
            && (leftWildcard.isUnbound()
                || sameShape(leftWildcard.type, rightWildcard.type, compared));
      }
      if (left instanceof ArrayType || right instanceof ArrayType) {
        return left instanceof ArrayType leftArray
            && right instanceof ArrayType rightArray
            && sameShape(leftArray.elemtype, rightArray.elemtype, compared);
      }
      if (left instanceof ClassType || right instanceof ClassType) {
        return left instanceof ClassType leftClass
            && right instanceof ClassType rightClass
            && leftClass.tsym.equals(rightClass.tsym)
            && sameShape(leftClass.getEnclosingType(), rightClass.getEnclosingType(), compared)
            && sameShapes(leftClass.getTypeArguments(), rightClass.getTypeArguments(), compared);
      }
      return types.isSameType(left, right);
    }

    /** Checks corresponding type lists for exact, annotation-independent shape agreement. */
    private boolean sameShapes(List<Type> left, List<Type> right, Map<Type, Set<Type>> compared) {
      if (left.size() != right.size()) {
        return false;
      }
      for (int i = 0; i < left.size(); i++) {
        if (!sameShape(left.get(i), right.get(i), compared)) {
          return false;
        }
      }
      return true;
    }
  }

  /** Uses the language-model variable symbol rather than comparing TypeVar wrapper identities. */
  private static Element variableSymbol(TypeVar variable) {
    return ((TypeVariable) variable).asElement();
  }

  /** Records a type pair by identity, returning true only on its first visit. */
  private static boolean markPairVisited(
      Map<Type, Set<Type>> pairs, Type declaration, Type attributed) {
    return pairs
        .computeIfAbsent(declaration, unused -> Collections.newSetFromMap(new IdentityHashMap<>()))
        .add(attributed);
  }
}
