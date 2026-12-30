package io.joern.csharpsrc2cpg.astcreation

import io.joern.csharpsrc2cpg.astcreation.BuiltinTypes.DotNetTypeMap
import io.joern.csharpsrc2cpg.datastructures.{CSharpMethod, FieldDecl}
import io.joern.csharpsrc2cpg.parser.DotNetJsonAst.*
import io.joern.csharpsrc2cpg.parser.{DotNetNodeInfo, ParserKeys}
import io.joern.csharpsrc2cpg.utils.Utils.{composeMethodFullName, composeMethodLikeSignature}
import io.joern.csharpsrc2cpg.{CSharpOperators, Constants}
import io.joern.x2cpg.{Ast, Defines, ValidationMode}
import io.shiftleft.codepropertygraph.generated.nodes.{NewLiteral, NewTypeRef}
import io.shiftleft.codepropertygraph.generated.{DispatchTypes, Operators}
import ujson.Value

import scala.annotation.tailrec
import scala.collection.mutable.ArrayBuffer
import scala.util.{Failure, Success, Try}
trait AstForExpressionsCreator(implicit withSchemaValidation: ValidationMode) { this: AstCreator =>

  def astForExpressionStatement(expr: DotNetNodeInfo): Seq[Ast] = {
    val expressionNode = createDotNetNodeInfo(expr.json(ParserKeys.Expression))
    astForExpression(expressionNode)
  }

  def astForExpression(expr: DotNetNodeInfo): Seq[Ast] = {
    expr.node match {
      case _: UnaryExpr                      => astForUnaryExpression(expr)
      case _: BinaryExpr                     => astForBinaryExpression(expr)
      case _: LiteralExpr                    => astForLiteralExpression(expr)
      case InvocationExpression              => astForInvocationExpression(expr)
      case AwaitExpression                   => astForAwaitExpression(expr)
      case ObjectCreationExpression          => astForObjectCreationExpression(expr)
      case SimpleMemberAccessExpression      => astForSimpleMemberAccessExpression(expr)
      case ElementAccessExpression           => astForElementAccessExpression(expr)
      case ImplicitArrayCreationExpression   => astForImplicitArrayCreationExpression(expr)
      case ConditionalExpression             => astForConditionalExpression(expr)
      case _: IdentifierNode                 => astForIdentifier(expr) :: Nil
      case ThisExpression                    => astForThisReceiver(expr) :: Nil
      case CastExpression                    => astForCastExpression(expr)
      case InterpolatedStringExpression      => astForInterpolatedStringExpression(expr)
      case ConditionalAccessExpression       => astForConditionalAccessExpression(expr)
      case SuppressNullableWarningExpression => astForSuppressNullableWarningExpression(expr)
      case CoalesceExpression                => astForCoalesceExpression(expr)
      case _: BaseLambdaExpression           => astForSimpleLambdaExpression(expr)
      case ParenthesizedExpression           => astForParenthesizedExpression(expr)
      case _                                 => notHandledYet(expr)
    }
  }

  private def astForCoalesceExpression(coalesceExpression: DotNetNodeInfo): Seq[Ast] = {
    val leftAst  = astForExpression(createDotNetNodeInfo(coalesceExpression.json(ParserKeys.Left)))
    val rightAst = astForExpression(createDotNetNodeInfo(coalesceExpression.json(ParserKeys.Right)))

    leftAst ++ rightAst
  }

  /** Attempts to decide if [[expr]] denotes a setter property reference, in which case returns its corresponding
    * [[CSharpMethod]] meta-data and class full name it belongs to.
    */
  private def tryResolveSetterInvocation(expr: DotNetNodeInfo): Option[(CSharpMethod, String)] = {
    val baseType = expr.node match {
      case SimpleMemberAccessExpression =>
        val base = createDotNetNodeInfo(expr.json(ParserKeys.Expression))
        Some(nodeTypeFullName(base))
      case IdentifierName =>
        scope.surroundingTypeDeclFullName
      case _ =>
        None
    }

    val fieldName = nameFromNode(expr)
    baseType.flatMap(x => scope.tryResolveSetterInvocation(fieldName, Some(x)).map((_, x)))
  }

  private def stripAssignmentFromOperator(operatorName: String): Option[String] = operatorName match {
    case Operators.assignmentPlus                 => Some(Operators.plus)
    case Operators.assignmentMinus                => Some(Operators.minus)
    case Operators.assignmentMultiplication       => Some(Operators.multiplication)
    case Operators.assignmentDivision             => Some(Operators.division)
    case Operators.assignmentExponentiation       => Some(Operators.exponentiation)
    case Operators.assignmentModulo               => Some(Operators.modulo)
    case Operators.assignmentShiftLeft            => Some(Operators.shiftLeft)
    case Operators.assignmentLogicalShiftRight    => Some(Operators.logicalShiftRight)
    case Operators.assignmentArithmeticShiftRight => Some(Operators.arithmeticShiftRight)
    case Operators.assignmentAnd                  => Some(Operators.and)
    case Operators.assignmentOr                   => Some(Operators.or)
    case Operators.assignmentXor                  => Some(Operators.xor)
    case _                                        => None
  }

  /** Mainly to abstract the lowering of +=, *=, etc. assignments when the LHS is a property. Takes care of building the
    * RHS appropriately, e.g. by expanding `P += RHS` into `set_P(get_P() + RHS)`, etc.
    * @param expr
    *   the full assignment expression, for `code`, `line`, etc.
    * @param assignOp
    *   the assignment operator, cf. [[Operators]]
    * @param setterInfo
    *   the setter meta-data, cf. [[tryResolveSetterInvocation]]
    */
  private def lowerSetterAssignmentRhs(
    expr: DotNetNodeInfo,
    assignOp: String,
    setterInfo: (CSharpMethod, String),
    receiver: Option[Ast],
    rhs: DotNetNodeInfo
  ): Seq[Ast] = {
    val (setterMethod, setterBaseType) = setterInfo
    val propertyName                   = setterMethod.name.stripPrefix("set_")
    val originalRhs                    = astForOperand(rhs)

    assignOp match {
      case Operators.assignment => originalRhs
      case _                    =>
        scope.tryResolveGetterInvocation(propertyName, Some(setterBaseType)) match {
          // Shouldn't happen, provided it is valid code. At any rate, log and emit the RHS verbatim.
          case None =>
            logger.warn(s"Couldn't find matching getter for $propertyName in ${code(expr)}")
            originalRhs
          case Some(getterMethod) =>
            stripAssignmentFromOperator(assignOp) match {
              case None =>
                logger.warn(s"Unrecognized assignment in ${code(expr)}")
                originalRhs
              case Some(opName) =>
                val getterInvocation = {
                  createInvocationAst(expr, getterMethod.name, Nil, receiver, Some(getterMethod), Some(setterBaseType))
                }
                val operatorCall =
                  operatorCallNode(expr, code(expr), opName, Some(setterMethod.returnType))
                callAst(operatorCall, getterInvocation +: originalRhs, None, None) :: Nil
            }
        }
    }
  }

  /** Lowers assignments such as `x.P = RHS` and `x.P += RHS` with `P` denoting a setter property into calls
    * `x.set_P(RHS)` and `x.set_P(x.get_P() + RHS)`.
    * @param assignExpr
    *   the full assignment expression, for `code`, `line` properties
    * @param assignOp
    *   the final assignment operator name, cf. [[Operators]]
    * @param setterInfo
    *   the setter meta-data, cf. [[tryResolveSetterInvocation]]
    */
  private def astForMemberAccessSetterAssignment(
    assignExpr: DotNetNodeInfo,
    lhs: DotNetNodeInfo,
    assignOp: String,
    rhs: DotNetNodeInfo,
    setterInfo: (CSharpMethod, String)
  ): Seq[Ast] = {

    val (setterMethod, setterBaseType) = setterInfo

    def createReceiver(): Option[Ast] = {
      if (setterMethod.isStatic) {
        None
      } else {
        val baseNode = createDotNetNodeInfo(lhs.json(ParserKeys.Expression))
        astForNode(baseNode).headOption
      }
    }

    val receiver      = createReceiver()
    val rhsAst        = lowerSetterAssignmentRhs(assignExpr, assignOp, setterInfo, receiver, rhs)
    val receiverClone = createReceiver()

    createInvocationAst(
      assignExpr,
      setterMethod.name,
      rhsAst,
      receiverClone,
      Some(setterMethod),
      Some(setterBaseType)
    ) :: Nil
  }

  /** Lowers assignments such as `P = RHS` and `P += RHS` with `P` an identifier denoting a setter property into calls
    * `set_P(RHS)` and `set_P(get_P() + RHS)`, respectively.
    * @param assignExpr
    *   the full assignment expression, for `code`, `line` properties.
    * @param assignOp
    *   the final assignment operator name, cf. [[Operators]]
    * @param setterInfo
    *   the setter meta-data, cf. [[tryResolveSetterInvocation]]
    */
  private def astForIdentifierSetterAssignment(
    assignExpr: DotNetNodeInfo,
    lhs: DotNetNodeInfo,
    assignOp: String,
    rhs: DotNetNodeInfo,
    setterInfo: (CSharpMethod, String)
  ): Seq[Ast] = {
    val (setterMethod, setterBaseType) = setterInfo
    val receiver      = Option.when(!setterMethod.isStatic)(astForThisReceiver(lhs, scope.surroundingTypeDeclFullName))
    val receiverClone = Option.when(!setterMethod.isStatic)(astForThisReceiver(lhs, scope.surroundingTypeDeclFullName))
    val rhsAst        = lowerSetterAssignmentRhs(assignExpr, assignOp, setterInfo, receiver, rhs)

    createInvocationAst(
      assignExpr,
      setterMethod.name,
      rhsAst,
      receiverClone,
      Some(setterMethod),
      Some(setterBaseType)
    ) :: Nil
  }

  /** Lowers assignments such as `x.P = RHS` and `P += RHS` where `P` denotes a setter property into a call
    * `x.set_P(RHS)` and `set_P(get_P() + RHS)`, respectively.
    *
    * @param assignExpr
    *   the full assignment expr, for `code`, `line` properties
    * @param setterInfo
    *   the setter meta-data, cf. [[tryResolveSetterInvocation]]
    * @param assignOp
    *   the final assignment operator name, cf. [[Operators]]
    */
  private def astForSetterAssignmentExpression(
    assignExpr: DotNetNodeInfo,
    setterInfo: (CSharpMethod, String),
    lhs: DotNetNodeInfo,
    assignOp: String,
    rhs: DotNetNodeInfo
  ): Seq[Ast] = {
    lhs.node match {
      case SimpleMemberAccessExpression =>
        astForMemberAccessSetterAssignment(assignExpr, lhs, assignOp, rhs, setterInfo)
      case IdentifierName => astForIdentifierSetterAssignment(assignExpr, lhs, assignOp, rhs, setterInfo)
      case _              =>
        logger.warn(s"Unsupported setter assignment: ${code(assignExpr)}")
        Nil
    }
  }

  /** Lowers arbitrary assignment `LHS = RHS`, `LHS += RHS`, etc. expressions.
    * @param assignExpr
    *   the full assignment, for `code`, `line` properties
    * @param assignOp
    *   the final assignment operator name, cf. [[Operators]]
    */
  private def astForAssignmentExpression(
    assignExpr: DotNetNodeInfo,
    lhs: DotNetNodeInfo,
    assignOp: String,
    rhs: DotNetNodeInfo
  ): Seq[Ast] = {
    // `x?.P = RHS` sets `P`, like `x.P = RHS`
    val target = lhs.node match {
      case ConditionalAccessExpression => withoutConditionalAccess(lhs).getOrElse(lhs)
      case _                           => lhs
    }
    tryResolveSetterInvocation(target) match {
      case Some(setterInfo) => astForSetterAssignmentExpression(assignExpr, setterInfo, target, assignOp, rhs)
      case None             => astForRegularAssignmentExpression(assignExpr, target, assignOp, rhs)
    }
  }

  private def astForRegularAssignmentExpression(
    assignExpr: DotNetNodeInfo,
    lhs: DotNetNodeInfo,
    assignOp: String,
    rhs: DotNetNodeInfo
  ): Seq[Ast] = {
    astForRegularBinaryExpression(assignExpr, lhs, assignOp, rhs)
  }

  private def astForParenthesizedExpression(parenExpr: DotNetNodeInfo): Seq[Ast] = {
    astForNode(parenExpr.json(ParserKeys.Expression))
  }

  private def astForAwaitExpression(awaitExpr: DotNetNodeInfo): Seq[Ast] = {
    /* fullName is the name in case of STATIC_DISPATCH */
    val node =
      callNode(awaitExpr, awaitExpr.code, CSharpOperators.await, CSharpOperators.await, DispatchTypes.STATIC_DISPATCH)
    val argAsts = astForNode(awaitExpr.json(ParserKeys.Expression))
    Seq(callAst(node, argAsts))
  }

  protected def astForExpressionElement(expressionElement: DotNetNodeInfo): Seq[Ast] = {
    astForNode(expressionElement.json(ParserKeys.Expression))
  }

  protected def astForLiteralExpression(_literalNode: DotNetNodeInfo): Seq[Ast] = {
    Seq(Ast(literalNode(_literalNode, code(_literalNode), nodeTypeFullName(_literalNode))))
  }

  protected def astForOperand(operandNode: DotNetNodeInfo): Seq[Ast] = {
    operandNode.node match {
      case IdentifierName =>
        (scope.findFieldInScope(nameFromNode(operandNode)), scope.lookupVariable(nameFromNode(operandNode))) match {
          case (Some(field), None) => createImplicitBaseFieldAccess(operandNode, field)
          case _                   => astForNode(operandNode)
        }
      case _ => astForNode(operandNode)
    }
  }

  private def createImplicitBaseFieldAccess(fieldNode: DotNetNodeInfo, field: FieldDecl): Seq[Ast] = {
    // TODO: Maybe this should be a TypeRef, like we recently started doing for javasrc?
    val baseNode = if (field.isStatic) {
      val name = scope.surroundingTypeDeclFullName.getOrElse(Defines.Any)
      identifierNode(fieldNode, name, name, field.typeFullName)
    } else {
      identifierNode(fieldNode, Constants.This, Constants.This, field.typeFullName)
    }

    fieldAccessAst(
      fieldNode,
      fieldNode,
      base = Ast(baseNode),
      code = s"${baseNode.code}.${field.name}",
      fieldName = field.name,
      fieldTypeFullName = field.typeFullName
    ) :: Nil
  }

  protected def astForUnaryExpression(unaryExpr: DotNetNodeInfo): Seq[Ast] = {
    val operatorToken = unaryExpr.json(ParserKeys.OperatorToken)(ParserKeys.Value).str
    val operatorName  = operatorToken match {
      case "+"  => Operators.plus
      case "-"  => Operators.minus
      case "++" =>
        if (unaryExpr.node.getClass == PostIncrementExpression.getClass) Operators.postIncrement
        else Operators.preIncrement
      case "--" =>
        if (unaryExpr.node.getClass == PostDecrementExpression.getClass) Operators.postDecrement
        else Operators.preDecrement
      case "~" => Operators.not
      case "!" => Operators.logicalNot
      case "&" => Operators.addressOf
    }

    val args     = createDotNetNodeInfo(unaryExpr.json(ParserKeys.Operand))
    val argsAst  = astForOperand(args)
    val callNode = operatorCallNode(unaryExpr, code(unaryExpr), operatorName, Some(nodeTypeFullName(args)))

    callAst(callNode, argsAst) :: Nil
  }

  private def astForBinaryExpression(binaryExpr: DotNetNodeInfo): Seq[Ast] = {
    val lhsNode       = createDotNetNodeInfo(binaryExpr.json(ParserKeys.Left))
    val rhsNode       = createDotNetNodeInfo(binaryExpr.json(ParserKeys.Right))
    val operatorToken = binaryExpr.json(ParserKeys.OperatorToken)(ParserKeys.Value).str
    val operatorName  = binaryOperatorsMap.getOrElse(
      operatorToken, {
        logger.warn(s"Unhandled operator '$operatorToken' for ${code(binaryExpr)}")
        CSharpOperators.unknown
      }
    )
    binaryExpr.node match {
      case _: AssignmentExpr => astForAssignmentExpression(binaryExpr, lhsNode, operatorName, rhsNode)
      case _                 => astForRegularBinaryExpression(binaryExpr, lhsNode, operatorName, rhsNode)
    }
  }

  /** @param binaryExpr
    *   the full binary expression, for `code`, `line`, etc.
    * @param operatorName
    *   the final operator name, cf. [[Operators]]
    */
  private def astForRegularBinaryExpression(
    binaryExpr: DotNetNodeInfo,
    lhs: DotNetNodeInfo,
    operatorName: String,
    rhs: DotNetNodeInfo
  ): Seq[Ast] = {
    val args         = astForOperand(lhs) ++: astForOperand(rhs)
    val typeFullName = fixedTypeOperators.get(operatorName).orElse(Some(getTypeFullNameFromAstNode(args)))
    val callNode     = operatorCallNode(binaryExpr, code(binaryExpr), operatorName, typeFullName)
    callAst(callNode, args) :: Nil
  }

  /** Handles the `= ...` part of the equals value clause, thus this only contains an RHS.
    */
  protected def astForEqualsValueClause(clause: DotNetNodeInfo): Seq[Ast] = {
    val rhsNode = createDotNetNodeInfo(clause.json(ParserKeys.Value))
    astForNode(rhsNode)
  }

  protected def astForArrayInitializerExpression(arrayInitializerExpression: DotNetNodeInfo): Seq[Ast] = {
    astForCollectionStaticInitializer(arrayInitializerExpression, ParserKeys.Expressions)
  }

  protected def astForCollectionExpression(collectionExpression: DotNetNodeInfo): Seq[Ast] = {
    astForCollectionStaticInitializer(collectionExpression, ParserKeys.Elements)
  }

  private def astForCollectionStaticInitializer(
    arrayInitializerExpression: DotNetNodeInfo,
    elementParserKey: String
  ): Seq[Ast] = {
    val MAX_INITIALIZERS = 1000

    val elements = arrayInitializerExpression.json(elementParserKey).arr

    val nestedExpressionsExists =
      Try(elements.map(createDotNetNodeInfo).map(_.json(elementParserKey))).getOrElse(ArrayBuffer.empty).nonEmpty

    // We have more expressions in our expressions, which means we have a 2+D array, parse these
    val args: Seq[Ast] =
      if (nestedExpressionsExists)
        elements.map(createDotNetNodeInfo).flatMap(astForCollectionStaticInitializer(_, elementParserKey)).toSeq
      else elements.slice(0, MAX_INITIALIZERS).map(createDotNetNodeInfo).flatMap(astForNode).toSeq

    val typeFullName = elementParserKey match {
      case ParserKeys.Expressions => s"${getTypeFullNameFromAstNode(args)}[]"
      case ParserKeys.Elements    => "System.List"
    }

    val callNode = operatorCallNode(
      arrayInitializerExpression,
      arrayInitializerExpression.json(ParserKeys.MetaData)(ParserKeys.Code).str,
      Operators.arrayInitializer,
      typeFullName = Some(typeFullName)
    )

    val ast = callAst(callNode, args)

    // TODO: This will work as expected for 1D collections, but is going to require some thinking for 2+D arrays since we
    //  will have to keep track of the number of elements in each sub-array
    if (elements.size > MAX_INITIALIZERS) {
      val placeholder = NewLiteral()
        .typeFullName(Defines.Any)
        .code("<too-many-initializers>")
        .lineNumber(arrayInitializerExpression.lineNumber)
        .columnNumber(arrayInitializerExpression.columnNumber)

      Seq(ast.withChild(Ast(placeholder)).withArgEdge(callNode, placeholder))
    } else {
      Seq(ast)
    }
  }

  private def createInvocationAst(
    invocationExpr: DotNetNodeInfo,
    callName: String,
    arguments: Seq[Ast],
    baseAst: Option[Ast],
    methodMetaData: Option[CSharpMethod],
    baseTypeFullName: Option[String]
  ): Ast = {
    val methodSignature = methodMetaData match {
      case Some(m) =>
        val returnType = DotNetTypeMap.getOrElse(m.returnType, m.returnType)
        composeMethodLikeSignature(returnType, m.parameterTypes.filterNot(_._1 == Constants.This).map(_._2))
      case None => Defines.UnresolvedSignature
    }

    val methodFullName = baseTypeFullName match {
      case Some(typeFullName) => composeMethodFullName(typeFullName, callName, methodSignature)
      case _                  => composeMethodFullName(Defines.UnresolvedNamespace, callName, methodSignature)
    }
    val dispatchType = methodMetaData
      .map(_.isStatic)
      .map {
        case true  => DispatchTypes.STATIC_DISPATCH
        case false => DispatchTypes.DYNAMIC_DISPATCH
      }
      .getOrElse(DispatchTypes.STATIC_DISPATCH)

    val _callAst = callAst(
      callNode(
        invocationExpr,
        code(invocationExpr),
        callName,
        methodFullName,
        dispatchType,
        Option(methodSignature),
        methodMetaData.map(_.returnType)
      ),
      arguments,
      baseAst
    )

    _callAst
  }

  /** Handles expressions like `foo.Bar()`. If `Bar` can't be found inside `foo`'s class, attempts to find a compatible
    * extension method. If all fails, an AST is still produced.
    */
  private def astForMemberAccessInvocation(
    invocationExpr: DotNetNodeInfo,
    baseAst: Option[Ast],
    argumentList: DotNetNodeInfo,
    callName: String
  ): Seq[Ast] = {

    val baseTypeFullName = Some(getTypeFullNameFromAstNode(baseAst.toList)).filterNot(_ == Defines.Any)
    val arguments        = astForArgumentList(argumentList, baseTypeFullName)
    val argTypes         = arguments.map(getTypeFullNameFromAstNode).toList

    val byMethod         = scope.tryResolveMethodInvocation(callName, argTypes, baseTypeFullName)
    lazy val byExtMethod = scope.tryResolveExtensionMethodInvocation(baseTypeFullName, callName, argTypes)

    val (method, baseType) = byMethod
      .map(x => (Some(x), baseTypeFullName))
      .orElse(byExtMethod.map(x => (Some(x._1), Some(x._2))))
      .getOrElse((None, baseTypeFullName))

    createInvocationAst(invocationExpr, callName, arguments, baseAst, method, baseType) :: Nil
  }

  private def astForIdentifierInvocation(
    invocationExpr: DotNetNodeInfo,
    argumentList: DotNetNodeInfo,
    callName: String
  ): Seq[Ast] = {
    // This is when a call is made directly, which could also be made from a static import
    // The arguments are lowered only once, because lowering a lambda also stores its method in the graph
    val arguments                          = astForArgumentList(argumentList)
    val argTypes                           = arguments.map(getTypeFullNameFromAstNode).toList
    val (receiver, baseType, method, args) = scope
      .tryResolveMethodInvocation(callName, argTypes)
      .orElse(scope.tryResolveMethodInvocation(callName, argTypes, scope.surroundingTypeDeclFullName)) match {
      case Some(methodMetaData) if methodMetaData.isStatic =>
        // If static, create implicit type identifier explicitly
        val typeMetaData = scope.typeForMethod(methodMetaData)
        val typeName     = typeMetaData.flatMap(_.name.split("[.]").lastOption).getOrElse(Defines.Any)
        val typeFullName = typeMetaData.map(_.name)
        val receiverNode = Ast(identifierNode(invocationExpr, typeName, typeName, typeFullName.getOrElse(Defines.Any)))
        (Option(receiverNode), typeFullName, Option(methodMetaData), arguments)
      case Some(methodMetaData) =>
        // If dynamic, create implicit `this` identifier explicitly
        val typeMetaData = scope.typeForMethod(methodMetaData)
        val typeFullName = typeMetaData.map(_.name)
        val thisAst      = astForThisReceiver(invocationExpr, typeFullName)
        (Option(thisAst), typeMetaData.map(_.name), Option(methodMetaData), arguments)
      case None =>
        (None, None, None, Seq.empty[Ast])
    }

    createInvocationAst(invocationExpr, callName, args, receiver, method, baseType) :: Nil
  }

  private def astForInvocationExpression(invocationExpr: DotNetNodeInfo): Seq[Ast] = {
    val expression   = withoutSuppressNullableWarning(createDotNetNodeInfo(invocationExpr.json(ParserKeys.Expression)))
    val argumentList = createDotNetNodeInfo(invocationExpr.json(ParserKeys.ArgumentList))

    expression.node match {
      case SimpleMemberAccessExpression =>
        val baseAst = astForNode(createDotNetNodeInfo(expression.json(ParserKeys.Expression)))
        astForMemberAccessInvocation(invocationExpr, baseAst.headOption, argumentList, nameFromNode(expression))
      case IdentifierName | GenericName | MemberBindingExpression =>
        astForIdentifierInvocation(invocationExpr, argumentList, nameFromNode(expression))
      case _ =>
        // The value of any other expression is a delegate, e.g. `handlers[0](x)`, which is short for
        // `handlers[0].Invoke(x)`
        astForMemberAccessInvocation(invocationExpr, astForNode(expression).headOption, argumentList, "Invoke")
    }
  }

  @tailrec
  private def withoutSuppressNullableWarning(expr: DotNetNodeInfo): DotNetNodeInfo = expr.node match {
    case SuppressNullableWarningExpression =>
      withoutSuppressNullableWarning(createDotNetNodeInfo(expr.json(ParserKeys.Operand)))
    case _ => expr
  }

  /** Handles expressions like `foo.MyField`, where `MyField` is known to be a getter property. Getters are lowered into
    * calls, e.g. (a) System.Console.Out becomes System.Console.get_Out(), because it's a static method; (b) x.KeyChar
    * becomes System.ConsoleKeyInfo.get_KeyChar(x), because it's a dynamic method.
    */
  private def astForMemberAccessGetterExpression(
    getter: CSharpMethod,
    baseAst: Ast,
    baseTypeFullName: String,
    accessExpr: DotNetNodeInfo
  ): Seq[Ast] = {
    if (getter.isStatic) {
      val signature      = composeMethodLikeSignature(getter.returnType, Nil)
      val methodFullName = composeMethodFullName(baseTypeFullName, getter.name, signature)
      callAst(
        callNode(
          accessExpr,
          code(accessExpr),
          getter.name,
          methodFullName,
          DispatchTypes.STATIC_DISPATCH,
          Option(signature),
          Option(getter.returnType)
        )
      ) :: Nil
    } else {
      val signature      = composeMethodLikeSignature(getter.returnType, baseTypeFullName :: Nil)
      val methodFullName = composeMethodFullName(baseTypeFullName, getter.name, signature)
      callAst(
        callNode(
          accessExpr,
          code(accessExpr),
          getter.name,
          methodFullName,
          DispatchTypes.DYNAMIC_DISPATCH,
          Option(signature),
          Option(getter.returnType)
        ),
        base = Some(baseAst)
      ) :: Nil
    }
  }

  private def astForSimpleMemberAccessExpression(accessExpr: DotNetNodeInfo): Seq[Ast] = {
    val fieldIdentifierName = nameFromNode(accessExpr)
    val base                = createDotNetNodeInfo(accessExpr.json(ParserKeys.Expression))
    val baseAst             = astForNode(base).headOption.getOrElse(Ast(unknownNode(base, code(base))))
    val baseTypeFullName    = getTypeFullNameFromAstNode(baseAst)

    // The typical field access resolving mechanism
    lazy val byFieldAccess = scope.tryResolveFieldAccess(fieldIdentifierName, Some(baseTypeFullName))

    // Getters look like fields, but are underneath `get_`-prefixed methods
    lazy val byPropertyName = scope.tryResolveGetterInvocation(fieldIdentifierName, Some(baseTypeFullName))

    // accessExpr might be a qualified name e.g. `System.Console`, in which case `System` (baseAst) is not a type
    // but a namespace. In this scenario, we look up the entire expression
    lazy val byQualifiedName = scope.tryResolveTypeReference(accessExpr.code)

    val (typeFullName, isGetter) = byFieldAccess
      .map(x => (x.typeName, false))
      .orElse(byPropertyName.map(x => (x.returnType, true)))
      .orElse(byQualifiedName.map(x => (x.name, false)))
      .map((typeName, isGetter) => (scope.tryResolveTypeReference(typeName).map(_.name).getOrElse(typeName), isGetter))
      .getOrElse((Defines.Any, false))

    if (isGetter) astForMemberAccessGetterExpression(byPropertyName.get, baseAst, baseTypeFullName, accessExpr)
    else fieldAccessAst(accessExpr, accessExpr, baseAst, code(accessExpr), fieldIdentifierName, typeFullName) :: Nil
  }

  protected def astForElementAccessExpression(elementAccessExpression: DotNetNodeInfo): Seq[Ast] = {
    val baseAst   = astForExpression(createDotNetNodeInfo(elementAccessExpression.json(ParserKeys.Expression)))
    val indexAsts = createDotNetNodeInfo(elementAccessExpression.json(ParserKeys.ArgumentList))
      .json(ParserKeys.Arguments)
      .arr
      .map(createDotNetNodeInfo)
      .flatMap(argument => astForExpression(createDotNetNodeInfo(argument.json(ParserKeys.Expression))))
    val callNode =
      operatorCallNode(
        elementAccessExpression,
        elementAccessExpression.code,
        Operators.indexAccess,
        typeFullName = None
      )

    // `a[i, j]` is one access with two indexes. A call per index would give `a` two parents.
    callAst(callNode, baseAst ++ indexAsts) :: Nil
  }

  def astForObjectCreationExpression(objectCreation: DotNetNodeInfo): Seq[Ast] = {
    val dispatchType = DispatchTypes.STATIC_DISPATCH
    val typeFullName = Try(createDotNetNodeInfo(objectCreation.json(ParserKeys.Type))).toOption
      .map(nodeTypeFullName)
      .getOrElse(Defines.Any)

    val arguments = Try(astForArgumentList(createDotNetNodeInfo(objectCreation.json(ParserKeys.ArgumentList))))
      .getOrElse(Seq.empty)
    // TODO: Handle signature
    val signature      = None
    val name           = Defines.ConstructorMethodName
    val methodFullName = s"$typeFullName.$name"
    val _callNode      = callNode(
      objectCreation,
      code(objectCreation),
      name,
      methodFullName,
      dispatchType,
      signature,
      Option(typeFullName)
    )

    val constructorAst = callAst(_callNode, arguments, Option(Ast(thisNode)))
    val initializer = objectCreation.json.obj.get(ParserKeys.Initializer).filterNot(_.isNull).map(createDotNetNodeInfo)
    initializer match {
      case Some(init) if init.json(ParserKeys.Expressions).arr.nonEmpty =>
        astForInitializedObject(objectCreation, constructorAst, typeFullName, init) :: Nil
      case _ => constructorAst :: Nil
    }
  }

  /** Lowers `new Foo(x) { Bar = y }` to a block that creates the object, sets its members and evaluates to it:
    * {{{
    *   <tmp>0 = new Foo(x)
    *   <tmp>0.Bar = y
    *   <tmp>0
    * }}}
    *
    * @param node
    *   the expression to lower.
    * @param objectAst
    *   creates or reads the object that `initializer` applies to.
    */
  private def astForInitializedObject(
    node: DotNetNodeInfo,
    objectAst: Ast,
    typeFullName: String,
    initializer: DotNetNodeInfo
  ): Ast = {
    val tmpName  = nextTmpName()
    val tmpLocal = localNode(node, tmpName, tmpName, typeFullName)

    def tmpAst(): Ast = {
      val tmpIdentifier = identifierNode(node, tmpName, tmpName, typeFullName)
      Ast(tmpIdentifier).withRefEdge(tmpIdentifier, tmpLocal)
    }

    val assignmentNode = operatorCallNode(node, s"$tmpName = ${code(node)}", Operators.assignment, Option(typeFullName))
    val assignmentAst  = callAst(assignmentNode, Seq(tmpAst(), objectAst))
    val memberAsts     = astsForInitializerExpressions(initializer, tmpName, () => tmpAst(), typeFullName)

    blockAst(
      blockNode(node, code(node), typeFullName),
      (Ast(tmpLocal) +: assignmentAst +: memberAsts :+ tmpAst()).toList
    )
  }

  /** The assignments an initializer stands for, on the object `base` creates the AST of.
    *
    * An element of a collection is written as an assignment to its index, instead of a call to the collection's `Add`,
    * which does not occur in the code. The code of a target starts with `baseName`, because the data flow engine tells
    * the members of different objects apart by their code.
    */
  private def astsForInitializerExpressions(
    initializer: DotNetNodeInfo,
    baseName: String,
    base: () => Ast,
    baseTypeFullName: String
  ): Seq[Ast] = {
    val maxElements = 1000

    def indexAccessAst(node: DotNetNodeInfo, targetCode: String, indexAsts: Seq[Ast]): Ast =
      callAst(operatorCallNode(node, targetCode, Operators.indexAccess, None), base() +: indexAsts)

    def elementAccessAst(node: DotNetNodeInfo, index: Int): Ast = {
      val indexAst = Ast(literalNode(node, index.toString, BuiltinTypes.DotNetTypeMap(BuiltinTypes.Int)))
      indexAccessAst(node, s"$baseName[$index]", indexAst :: Nil)
    }

    def assignmentAst(node: DotNetNodeInfo, target: Ast, value: Seq[Ast]): Ast =
      callAst(operatorCallNode(node, Operators.assignment, None), target +: value)

    def astForInitializerExpression(expression: DotNetNodeInfo, index: Int): Ast = expression.node match {
      case SimpleAssignmentExpression =>
        val left  = createDotNetNodeInfo(expression.json(ParserKeys.Left))
        val right = createDotNetNodeInfo(expression.json(ParserKeys.Right))

        val (target, targetTypeFullName) = left.node match {
          case ImplicitElementAccess =>
            val argumentList = createDotNetNodeInfo(left.json(ParserKeys.ArgumentList))
            val target       = () => indexAccessAst(left, s"$baseName${code(left)}", astForArgumentList(argumentList))
            (target, Defines.Any)
          case _ =>
            val memberName   = nameFromNode(left)
            val typeFullName = initializedMemberType(memberName, baseTypeFullName)
            (() => fieldAccessAst(left, left, base(), s"$baseName.$memberName", memberName, typeFullName), typeFullName)
        }

        right.node match {
          // `Foo = { Bar = x }` sets members of the object that `Foo` already holds
          case ObjectInitializerExpression | CollectionInitializerExpression =>
            val value = astForInitializedObject(right, target(), targetTypeFullName, right)
            assignmentAst(expression, target(), value :: Nil)
          case _ =>
            assignmentAst(expression, target(), astForOperand(right))
        }
      case ComplexElementInitializerExpression =>
        // `{ key, value }` in a dictionary, or the arguments of any other `Add`. All of them end up in the collection.
        val parts = expression.json(ParserKeys.Expressions).arr.toSeq.map(createDotNetNodeInfo).flatMap(astForOperand)
        val value = callAst(operatorCallNode(expression, Operators.arrayInitializer, None), parts)
        assignmentAst(expression, elementAccessAst(expression, index), value :: Nil)
      case _ =>
        assignmentAst(expression, elementAccessAst(expression, index), astForOperand(expression))
    }

    initializer
      .json(ParserKeys.Expressions)
      .arr
      .toSeq
      .take(maxElements)
      .map(createDotNetNodeInfo)
      .zipWithIndex
      .flatMap { case (expression, index) =>
        // The object is still worth keeping, and so is the rest of the file, if one of its values cannot be lowered
        scope.tryAndRestore(astForInitializerExpression(expression, index)) match {
          case Success(ast)       => ast :: Nil
          case Failure(exception) =>
            logger.warn(s"Could not lower '${code(expression)}' in an initializer", exception)
            Nil
        }
      }
  }

  private def initializedMemberType(memberName: String, baseTypeFullName: String): String =
    scope
      .tryResolveFieldAccess(memberName, Some(baseTypeFullName))
      .map(_.typeName)
      .orElse(scope.tryResolveGetterInvocation(memberName, Some(baseTypeFullName)).map(_.returnType))
      .map(typeName => scope.tryResolveTypeReference(typeName).map(_.name).getOrElse(typeName))
      .getOrElse(Defines.Any)

  private def astForArgumentList(argumentList: DotNetNodeInfo, baseTypeHint: Option[String] = None): Seq[Ast] = {
    argumentList
      .json(ParserKeys.Arguments)
      .arr
      .map(createDotNetNodeInfo)
      .flatMap { x =>
        val argExpression = createDotNetNodeInfo(x.json(ParserKeys.Expression))
        argExpression.node match {
          case _: BaseLambdaExpression =>
            astForSimpleLambdaExpression(argExpression, baseTypeHint)
          case _ => astForExpressionStatement(x)
        }
      }
      .toSeq
  }

  private def astForConditionalExpression(condExpr: DotNetNodeInfo): Seq[Ast] = {
    val conditionAst = astForNode(condExpr.json(ParserKeys.Condition))
    val whenTrue     = astForNode(condExpr.json(ParserKeys.WhenTrue))
    val whenFalse    = astForNode(condExpr.json(ParserKeys.WhenFalse))

    val typeFullName =
      Option(getTypeFullNameFromAstNode(whenTrue))
        .orElse(Option(getTypeFullNameFromAstNode(whenFalse)))
        .orElse(Option(Defines.Any))
    val callNode =
      operatorCallNode(condExpr, code(condExpr), Operators.conditional, typeFullName)

    Seq(callAst(callNode, conditionAst ++ whenTrue ++ whenFalse))
  }

  private def astForCastExpression(castExpr: DotNetNodeInfo): Seq[Ast] = {
    val typeFullName = nodeTypeFullName(createDotNetNodeInfo(castExpr.json(ParserKeys.Type)))

    val callNode = operatorCallNode(castExpr, castExpr.code, Operators.cast, Some(typeFullName))

    val typeNode = NewTypeRef()
      .code(nameFromNode(castExpr))
      .lineNumber(line(castExpr))
      .columnNumber(column(castExpr))
      .typeFullName(typeFullName)
    val typeAst = Ast(typeNode)

    // We can guarantee that there is an expression on the RHS
    val exprAst = astForExpression(createDotNetNodeInfo(castExpr.json(ParserKeys.Expression)))
    Seq(callAst(callNode, Seq(typeAst) ++ exprAst))
  }

  private def astForImplicitArrayCreationExpression(implArrExpr: DotNetNodeInfo): Seq[Ast] = {
    astForArrayInitializerExpression(createDotNetNodeInfo(implArrExpr.json(ParserKeys.Initializer)))
  }

  private def astForInterpolatedStringExpression(strExpr: DotNetNodeInfo): Seq[Ast] = {
    val contentAsts = strExpr
      .json(ParserKeys.Contents)
      .arr
      .map(createDotNetNodeInfo)
      .flatMap { expr =>
        expr.node match {
          case InterpolatedStringText => astForInterpolatedStringText(expr)
          case Interpolation          => astForInterpolation(expr)
          case _                      => Nil
        }
      }
      .toSeq

    // Collect all the parts of the interpolated string, and concatenate them to form the full code
    val code = strExpr
      .json(ParserKeys.Contents)
      .arr
      .map(createDotNetNodeInfo)
      .flatMap { node =>
        node.node match {
          case InterpolatedStringText =>
            Try(
              node
                .json(ParserKeys.TextToken)(ParserKeys.Value)
                .str
            ).toOption // Accessing node.json directly because DotNetNodeInfo contains stripped code, and does not contain braces
          case Interpolation => Try(node.json(ParserKeys.MetaData)(ParserKeys.Code).str).toOption
          case _             => None
        }
      }
      .mkString("")

    val _callNode = operatorCallNode(
      strExpr,
      s"$$\"$code\"",
      Operators.formatString,
      Option(BuiltinTypes.DotNetTypeMap(BuiltinTypes.String))
    )

    Seq(callAst(_callNode, contentAsts))
  }

  private def astForInterpolation(interpolationExpr: DotNetNodeInfo): Seq[Ast] = {
    astForNode(interpolationExpr.json(ParserKeys.Expression))
  }

  private def astForInterpolatedStringText(interpolatedTextExpr: DotNetNodeInfo): Seq[Ast] = {
    Seq(
      Ast(
        literalNode(interpolatedTextExpr, code(interpolatedTextExpr), BuiltinTypes.DotNetTypeMap(BuiltinTypes.String))
      )
    )
  }

  /** Handles `x?.y` expressions as if they were `x.y`.
    *
    * The parser keeps the part after `?` as a complete expression, whose innermost receiver is left open: `.y` or
    * `[0]`. Filling in `x` there gives the expression without `?`, whatever else follows in the chain.
    */
  private def astForConditionalAccessExpression(condAccExpr: DotNetNodeInfo): Seq[Ast] = {
    withoutConditionalAccess(condAccExpr) match {
      case Some(rewritten) => astForNode(rewritten)
      case None            =>
        logger.warn(s"Failed to rewrite ${code(condAccExpr)}. Only its receiver is kept")
        astForNode(createDotNetNodeInfo(condAccExpr.json(ParserKeys.Expression)))
    }
  }

  private def withoutConditionalAccess(condAccExpr: DotNetNodeInfo): Option[DotNetNodeInfo] = {
    val receiver = createDotNetNodeInfo(condAccExpr.json(ParserKeys.Expression))
    withReceiver(createDotNetNodeInfo(condAccExpr.json(ParserKeys.WhenNotNull)), receiver)
  }

  /** Fills in the open receiver of an expression that follows a `?`. */
  private def withReceiver(expr: DotNetNodeInfo, receiver: DotNetNodeInfo): Option[DotNetNodeInfo] = {
    def rewrite(kind: String, replacements: (String, DotNetNodeInfo)*): DotNetNodeInfo = {
      val json = ujson.Obj.from(expr.json.obj.toSeq)
      replacements.foreach { case (key, node) => json(key) = node.json }
      val metaData = ujson.Obj.from(expr.json(ParserKeys.MetaData).obj.toSeq)
      metaData(ParserKeys.Kind) = s"ast.$kind"
      metaData(ParserKeys.Code) = s"${receiver.code}?${expr.code}"
      List(ParserKeys.LineStart, ParserKeys.ColumnStart).foreach { key =>
        metaData(key) = receiver.json(ParserKeys.MetaData)(key)
      }
      json(ParserKeys.MetaData) = metaData
      createDotNetNodeInfo(json)
    }

    def child(key: String): DotNetNodeInfo = createDotNetNodeInfo(expr.json(key))

    expr.node match {
      case MemberBindingExpression =>
        Some(rewrite(SimpleMemberAccessExpression.toString, ParserKeys.Expression -> receiver))
      case ElementBindingExpression =>
        Some(rewrite(ElementAccessExpression.toString, ParserKeys.Expression -> receiver))
      case SimpleMemberAccessExpression | ElementAccessExpression | InvocationExpression =>
        withReceiver(child(ParserKeys.Expression), receiver)
          .map(inner => rewrite(expr.node.toString, ParserKeys.Expression -> inner))
      case ConditionalAccessExpression =>
        withReceiver(child(ParserKeys.Expression), receiver).flatMap(withReceiver(child(ParserKeys.WhenNotNull), _))
      case SuppressNullableWarningExpression =>
        withReceiver(child(ParserKeys.Operand), receiver)
          .map(inner => rewrite(expr.node.toString, ParserKeys.Operand -> inner))
      case _ => None
    }
  }

  /** The `!` in `x!` only silences the compiler. */
  private def astForSuppressNullableWarningExpression(suppressNullableExpr: DotNetNodeInfo): Seq[Ast] =
    astForNode(createDotNetNodeInfo(suppressNullableExpr.json(ParserKeys.Operand)))

  protected def astForAttributeLists(attributeList: DotNetNodeInfo): Seq[Ast] = {
    attributeList.json(ParserKeys.Attributes).arr.map(createDotNetNodeInfo).map(astForAttribute).toSeq
  }

  private def astForAttribute(attribute: DotNetNodeInfo): Ast = {
    val attributeName = nameFromNode(attribute)
    val fullName      = nodeTypeFullName(attribute)
    val argumentAsts  =
      Try(astForArgumentList(createDotNetNodeInfo(attribute.json(ParserKeys.ArgumentList)))).getOrElse(Seq.empty[Ast])

    val _annotationNode = annotationNode(attribute, attribute.code, attributeName, fullName)
    annotationAst(_annotationNode, argumentAsts)
  }

  /** Lowers a pattern expression into a condition and then a declaration if one occurs.
    * @param isPatternExpression
    *   a pattern expression which may include a declaration.
    * @return
    *   a condition and then (potentially) declaration.
    */
  protected def astsForIsPatternExpression(isPatternExpression: DotNetNodeInfo): List[Ast] = {
    val pattern = createDotNetNodeInfo(isPatternExpression.json(ParserKeys.Pattern))

    val expressionNode = createDotNetNodeInfo(isPatternExpression.json(ParserKeys.Expression))
    val expression     = astForExpression(expressionNode)

    pattern.node match {
      case DeclarationPattern =>
        val designation = createDotNetNodeInfo(pattern.json(ParserKeys.Designation))
        val typeInfo    = createDotNetNodeInfo(pattern.json(ParserKeys.Type))

        val instanceOfCallNode =
          operatorCallNode(expressionNode, code(pattern), Operators.instanceOf, Option(BuiltinTypes.Bool))

        val assignmentAst = operatorCallNode(
          expressionNode,
          s"${typeInfo.code} ${designation.code} = ${expressionNode.code}",
          Operators.assignment,
          Option(nodeTypeFullName(typeInfo))
        )

        val designationAst = astForIdentifier(designation, nodeTypeFullName(typeInfo))

        val typeNode = NewTypeRef()
          .code(nodeTypeFullName(typeInfo))
          .lineNumber(line(expressionNode))
          .columnNumber(column(expressionNode))
          .typeFullName(nodeTypeFullName(typeInfo))

        val conditionAst      = callAst(instanceOfCallNode, expression :+ Ast(typeNode))
        val expressionClone   = astForExpression(expressionNode)
        val assignmentCallAst = callAst(assignmentAst, designationAst +: expressionClone)

        List(conditionAst, assignmentCallAst)
      case ConstantPattern =>
        val expr    = createDotNetNodeInfo(pattern.json(ParserKeys.Expression))
        val exprAst = astForExpression(expr)

        val typeFullName = nodeTypeFullName(expr)

        val equalCallNode =
          operatorCallNode(expr, code(pattern), Operators.equals, Option(BuiltinTypes.Bool))
        val equalCallAst = callAst(equalCallNode, expression ++ exprAst)

        List(equalCallAst)
      case x =>
        logger.warn(s"Unsupported pattern in pattern expression, $x")
        astForExpression(pattern).toList
    }
  }

}
