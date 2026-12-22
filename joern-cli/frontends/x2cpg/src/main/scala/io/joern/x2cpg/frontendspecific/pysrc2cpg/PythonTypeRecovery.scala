package io.joern.x2cpg.frontendspecific.pysrc2cpg

import io.joern.x2cpg.Defines
import io.joern.x2cpg.passes.frontend.*
import io.joern.x2cpg.passes.frontend.XTypeRecovery.AllNodeTypesFromNodeExt
import io.shiftleft.codepropertygraph.generated.nodes.*
import io.shiftleft.codepropertygraph.generated.{ControlStructureTypes, Cpg, DiffGraphBuilder, Operators, PropertyNames}
import io.shiftleft.semanticcpg.language.*
import io.shiftleft.semanticcpg.language.importresolver.*
import io.shiftleft.semanticcpg.language.operatorextension.OpNodes
import io.shiftleft.semanticcpg.language.operatorextension.OpNodes.FieldAccess

import scala.collection.mutable

private class PythonTypeRecovery(cpg: Cpg, state: XTypeRecoveryState, iteration: Int)
    extends XTypeRecovery[File](cpg, state, iteration) {

  override def compilationUnits: Iterator[File] = cpg.file.iterator

  override def generateRecoveryForCompilationUnitTask(
    unit: File,
    builder: DiffGraphBuilder
  ): RecoverForXCompilationUnit[File] = {
    new RecoverForPythonFile(cpg, unit, builder, state)
  }

}

/** Performs type recovery from the root of a compilation unit level
  */
private class RecoverForPythonFile(cpg: Cpg, cu: File, builder: DiffGraphBuilder, state: XTypeRecoveryState)
    extends RecoverForXCompilationUnit[File](cpg, cu, builder, state) {

  /** Replaces the `this` prefix with the Pythonic `self` prefix for instance methods of functions local to this
    * compilation unit.
    */
  override protected def fromNodeToLocalKey(node: AstNode): Option[LocalKey] =
    node match {
      case n: Method     => Option(CallAlias(n.name, Option("self")))
      case i: Identifier =>
        shadowedImportBinding(i).map(id => BoundLocal(i.name, id)).orElse(SBKey.fromNodeToLocalKey(i))
      case call: Call =>
        directReceiver(call)
          .flatMap(shadowedImportBinding)
          .orElse(fieldReceiver(call).map(_.id))
          .map(id => BoundReceiverCall(call.name, id))
          .orElse(SBKey.fromNodeToLocalKey(call))
      case local: Local =>
        separateImportBinding(local, local.name).orElse(SBKey.fromNodeToLocalKey(local))
      case parameter: MethodParameterIn =>
        separateImportBinding(parameter, parameter.name).orElse(SBKey.fromNodeToLocalKey(parameter))
      case _ => SBKey.fromNodeToLocalKey(node)
    }

  override def visitImport(i: Import): Unit = {
    if (i.importedAs.isDefined && i.importedEntity.isDefined) {

      val entityName = i.importedAs.get
      i.call.tag.flatMap(EvaluatedImport.tagToEvaluatedImport).foreach {
        case ResolvedMethod(fullName, alias, receiver, _) => symbolTable.put(CallAlias(alias, receiver), fullName)
        case ResolvedTypeDecl(fullName, _)                => symbolTable.put(LocalVar(entityName), fullName)
        case ResolvedMember(basePath, memberName, _)      =>
          val memberTypes = cpg.typeDecl
            .fullNameExact(basePath)
            .member
            .nameExact(memberName)
            .flatMap(m => m.typeFullName +: m.dynamicTypeHintFullName)
            .filterNot(_ == Defines.Any)
            .toSet
          symbolTable.put(LocalVar(entityName), memberTypes)
          // If the imported member is called, seed the call type directly.
          val fullName = createCallFromIdentifierTypeFullName(basePath, memberName)
          i.call.inAst.collectAll[Method].headOption.foreach { method =>
            method.ast.isCall.nameExact(entityName).foreach(call => symbolTable.append(call, Set(fullName)))
          }
        case UnknownMethod(fullName, alias, receiver, _) =>
          symbolTable.put(CallAlias(alias, receiver), fullName)
        case UnknownTypeDecl(fullName, _) =>
          symbolTable.put(LocalVar(entityName), fullName)
        case UnknownImport(path, _) =>
          symbolTable.put(CallAlias(entityName), path)
          symbolTable.put(LocalVar(entityName), path)
      }
    }
  }

  override def visitAssignments(a: OpNodes.Assignment): Set[String] = {
    a.argumentOut.l match {
      case List(i: Identifier, c: Call) if c.name.isBlank && c.signature.isBlank =>
        // This is usually some decorator wrapper
        c.argument.isMethodRef.headOption match {
          case Some(mRef) => visitIdentifierAssignedToMethodRef(i, mRef)
          case None       => super.visitAssignments(a)
        }
      case _ => super.visitAssignments(a)
    }
  }

  /** Determines if a function call is a constructor by following the heuristic that Python classes are typically
    * camel-case and start with an upper-case character.
    */
  override def isConstructor(c: Call): Boolean =
    isConstructor(c.name) && c.code.endsWith(")")

  override protected def isConstructor(name: String): Boolean =
    name.nonEmpty && name.charAt(0).isUpper

  /** If the parent method is module then it can be used as a field.
    */
  override def isFieldUncached(i: Identifier): Boolean =
    i.method.name.matches(s"(${Constants.moduleName}|${Constants.initName})") || super.isFieldUncached(i)

  override def visitIdentifierAssignedToOperator(i: Identifier, c: Call, operation: String): Set[String] = {
    operation match {
      case "<operator>.listLiteral"  => associateTypes(i, Set(s"${Constants.builtinPrefix}list"))
      case "<operator>.tupleLiteral" => associateTypes(i, Set(s"${Constants.builtinPrefix}tuple"))
      case "<operator>.dictLiteral"  => associateTypes(i, Set(s"${Constants.builtinPrefix}dict"))
      case "<operator>.setLiteral"   => associateTypes(i, Set(s"${Constants.builtinPrefix}set"))
      case Operators.conditional     => associateTypes(i, Set(s"${Constants.builtinPrefix}bool"))
      case Operators.indexAccess     =>
        c.argument.argumentIndex(1).isCall.foreach(setCallMethodFullNameFromBase)
        visitIdentifierAssignedToIndexAccess(i, c)
      case _ => super.visitIdentifierAssignedToOperator(i, c, operation)
    }
  }

  override def visitIdentifierAssignedToConstructor(i: Identifier, c: Call): Set[String] = {
    val constructorPaths = symbolTable.get(c).map(_.stripSuffix(s"$pathSep${Constants.initName}"))
    associateTypes(i, constructorPaths)
  }

  override def visitIdentifierAssignedToCall(i: Identifier, c: Call): Set[String] = {
    // Ignore the import call representation
    if (c.name.equals(Operators.importCall)) Set.empty
    // Stop custom annotation representation from hitting superclass
    else if (c.name.isBlank) Set.empty
    else super.visitIdentifierAssignedToCall(i, c)
  }

  private lazy val nonInstanceMethods = cu.ast.isMethodRef
    .filter { ref =>
      Iterator.single(ref).inAstMinusLeaf.isCall.takeWhile(_.name != Operators.assignment).exists { wrapper =>
        wrapper.astChildren.collectAll[Identifier].nameExact("classmethod", "staticmethod").nonEmpty
      }
    }
    .methodFullName
    .toSet

  private lazy val capturedLocals =
    cu.ast.collectAll[Local].filter(_.closureBindingId.isDefined).l.groupBy(_.closureBindingId)

  private val bindingsByDeclaration = mutable.Map.empty[Declaration, Set[Declaration]]

  private def bindingsOf(declaration: Declaration): Set[Declaration] =
    bindingsByDeclaration.getOrElseUpdate(
      declaration,
      Iterator
        .single(declaration)
        .repeat(_.closureBinding.flatMap { capture =>
          capturedLocals.getOrElse(capture.closureBindingId, Nil)
        })(using _.emit.dedup)
        .toSet
    )

  private lazy val receiverImports = importNodes
    .flatMap { imported =>
      for {
        name       <- imported.importedAs.iterator
        assignment <- imported.call.astParent.isCall.nameExact(Operators.assignment)
        binding    <- assignment.argument.argumentIndex(1).isIdentifier.refsTo
      } yield name -> (assignment, binding)
    }
    .l
    .groupMap(_._1)(_._2)

  private def writesTo(binding: Declaration): Iterator[Call] =
    binding._refIn.collectAll[Identifier].flatMap { reference =>
      reference.inCall.filter { call =>
        call.name == "<operator>.delete" ||
        (reference.argumentIndex == 1 && call.name.startsWith(Operators.assignment))
      }
    }

  private def precedes(first: AstNode, second: AstNode): Option[Boolean] =
    first.lineNumber.zip(second.lineNumber).flatMap { case (firstLine, secondLine) =>
      if (firstLine == secondLine) first.columnNumber.zip(second.columnNumber).map(_ < _)
      else Some(firstLine < secondLine)
    }

  private def mayWriteBefore(write: Call, base: Identifier): Boolean =
    write.method != base.method || (
      !Iterator.single(base).inAstMinusLeaf.contains(write) &&
        (precedes(write, base).getOrElse(true) ||
          Iterator
            .single(write)
            .inAstMinusLeaf
            .isControlStructure
            .controlStructureTypeExact(ControlStructureTypes.FOR, ControlStructureTypes.WHILE)
            .exists(Iterator.single(base).inAstMinusLeaf.contains(_)))
    )

  private def isBoundInstanceReceiver(base: Identifier): Boolean =
    base.refsTo.collectAll[MethodParameterIn].exists { parameter =>
      parameter.index == 0 && parameter.method == base.method &&
      !nonInstanceMethods.contains(parameter.method.fullName) &&
      !bindingsOf(parameter).iterator.flatMap(writesTo).exists(mayWriteBefore(_, base))
    }

  private def matchingImports(base: Identifier, imports: List[(Call, Declaration)]): List[Call] = {
    val references = base.refsTo.toSet
    imports
      .filter { case (assignment, declaration) =>
        val bindings       = bindingsOf(declaration)
        val relevantWrites = bindings.iterator.flatMap(writesTo).filter(mayWriteBefore(_, base))
        val sameMethod     = assignment.method == base.method
        val inScope        = Iterator.single(assignment).parentBlock.headOption.exists { block =>
          if (sameMethod) Iterator.single(base).inAstMinusLeaf.contains(block)
          else Iterator.single(block).inAstMinusLeaf.isControlStructure.isEmpty
        }
        references.exists(bindings.contains) && inScope &&
        (!sameMethod || precedes(assignment, base).contains(true)) &&
        relevantWrites.forall(_.argument.argumentIndex(2).isCall.nameExact(Operators.importCall).nonEmpty)
      }
      .map(_._1)
      .distinct
  }

  private def directReceiver(call: Call): Option[Identifier] =
    call.argument.argumentIndex(0).isIdentifier.headOption

  private def fieldReceiver(call: Call): Option[Call] =
    call.argument.argumentIndex(0).isCall.nameExact(Operators.fieldAccess).headOption

  // The direct receiver lookup handles module imports. From-imported members keep their existing resolution.
  private lazy val moduleImports = receiverImports.flatMap { case (name, imports) =>
    val modules = imports.filter { case (assignment, _) =>
      assignment.argument.argumentIndex(2).isCall.argument.code.headOption.contains("")
    }
    Option.when(modules.nonEmpty)(name -> modules)
  }

  private def separateImportBinding(declaration: Declaration, name: String): Option[LocalKey] =
    moduleImports
      .get(name)
      .filterNot(_.exists { case (_, imported) =>
        bindingsOf(imported).contains(declaration)
      })
      .map(_ => BoundLocal(name, declaration.id))

  private val shadowedBindings = mutable.Map.empty[Identifier, Option[Long]]

  private def shadowedImportBinding(receiver: Identifier): Option[Long] =
    shadowedBindings.getOrElseUpdate(
      receiver,
      moduleImports.get(receiver.name).flatMap { imports =>
        val assignment  = receiver.inCall.nameExact(Operators.assignment).filter(_ => receiver.argumentIndex == 1)
        val bindsModule = assignment.headOption match {
          case Some(write) => imports.exists(_._1 == write)
          case None        => matchingImports(receiver, imports).nonEmpty
        }
        Option.unless(bindsModule)(receiver.refsTo.headOption.fold(receiver.id)(_.id))
      }
    )

  override protected def allowUnqualifiedCallAlias(call: Call): Boolean =
    fieldReceiver(call).isEmpty && directReceiver(call).forall(shadowedImportBinding(_).isEmpty)

  private def scopedReceiverTypes(receiver: Identifier): Set[String] =
    symbolTable.get(receiver) ++ receiver.refsTo.collectAll[MethodParameterIn].flatMap(_.getKnownTypes)

  override protected def getReceiverIdentifierTypes(receiver: Identifier): Set[String] =
    if (shadowedImportBinding(receiver).nonEmpty) scopedReceiverTypes(receiver)
    else super.getReceiverIdentifierTypes(receiver)

  override protected def visitIdentifierAssignedToCallRetVal(target: Identifier, call: Call): Set[String] = {
    directReceiver(call) match {
      case Some(receiver) if shadowedImportBinding(receiver).nonEmpty && !symbolTable.contains(call) =>
        val methodNames = scopedReceiverTypes(receiver).map(createCallFromIdentifierTypeFullName(_, call.name)).toSeq
        associateTypes(target, methodReturnValues(methodNames))
      case _ => super.visitIdentifierAssignedToCallRetVal(target, call)
    }
  }

  override protected def getReceiverFieldLoadTypes(fieldAccess: FieldAccess): Set[String] = {
    fieldAccess.argumentOut.l match {
      case List(base: Identifier, _) if base.name == "self" =>
        if (isBoundInstanceReceiver(base)) super.getReceiverFieldLoadTypes(fieldAccess) else Set.empty
      case List(base: Identifier, field: FieldIdentifier) if receiverImports.contains(base.name) =>
        val imports     = matchingImports(base, receiverImports(base.name))
        val moduleTypes = imports.iterator
          .flatMap(_.argument.argumentIndex(2).isCall.tag)
          .flatMap(EvaluatedImport.tagToEvaluatedImport)
          .collect { case UnknownImport(path, _) => path }
          .toSet
        if (moduleTypes.nonEmpty) {
          getInterproceduralTypes(getFieldName(fieldAccess), field.canonicalName, Set.empty, moduleTypes)
        } else if (imports.nonEmpty) {
          super.getReceiverFieldLoadTypes(fieldAccess)
        } else {
          Set.empty
        }
      case _ => super.getReceiverFieldLoadTypes(fieldAccess)
    }
  }

  override def getFieldLoadTypes(fa: FieldAccess): Set[String] = {
    val fieldParents = getFieldParents(fa)
    fa.astChildren.l match {
      case List(base: Identifier, fi: FieldIdentifier) if base.name.equals("self") && fieldParents.nonEmpty =>
        val referencedFields = cpg.typeDecl.fullNameExact(fieldParents.toSeq*).member.nameExact(fi.canonicalName)
        referencedFields
          .flatMap(field => field.typeFullName +: field.dynamicTypeHintFullName)
          .filterNot(_ == Constants.ANY)
          .toSet
      case _ => super.getFieldLoadTypes(fa)
    }
  }

  override def getTypesFromCall(c: Call): Set[String] = c.name match {
    case "<operator>.listLiteral"  => Set(s"${Constants.builtinPrefix}list")
    case "<operator>.tupleLiteral" => Set(s"${Constants.builtinPrefix}tuple")
    case "<operator>.dictLiteral"  => Set(s"${Constants.builtinPrefix}dict")
    case "<operator>.setLiteral"   => Set(s"${Constants.builtinPrefix}set")
    case _ if isConstructor(c) && !symbolTable.contains(c) && directReceiver(c).exists(symbolTable.contains) =>
      setCallMethodFullNameFromBase(c)
      super.getTypesFromCall(c)
    case _ => super.getTypesFromCall(c)
  }

  override def getFieldParents(fa: FieldAccess): Set[String] = {
    if (fa.method.name == Constants.moduleName) {
      Set(fa.method.fullName)
    } else if (fa.method.typeDecl.nonEmpty) {
      val parentTypes       = fa.method.typeDecl.fullName.toSet
      val baseTypeFullNames = cpg.typeDecl.fullNameExact(parentTypes.toSeq*).inheritsFromTypeFullName.toSet
      (parentTypes ++ baseTypeFullNames).filterNot(_.matches("(?i)(any|object)"))
    } else {
      super.getFieldParents(fa)
    }
  }

  private def isPyString(s: String): Boolean =
    (s.startsWith("\"") || s.startsWith("'")) && (s.endsWith("\"") || s.endsWith("'"))

  override def getLiteralType(l: Literal): Set[String] = {
    val literalTypes = (l.code match {
      case code if code.toIntOption.isDefined                  => Some(s"${Constants.builtinPrefix}int")
      case code if code.toDoubleOption.isDefined               => Some(s"${Constants.builtinPrefix}float")
      case code if "True".equals(code) || "False".equals(code) => Some(s"${Constants.builtinPrefix}bool")
      case code if code.equals("None")                         => Some(s"${Constants.builtinPrefix}None")
      case code if isPyString(code)                            => Some(s"${Constants.builtinPrefix}str")
      case _                                                   => None
    }).toSet
    setTypes(l, literalTypes.toSeq)
    literalTypes
  }

  override def createCallFromIdentifierTypeFullName(typeFullName: String, callName: String): String = {
    lazy val tName = typeFullName.split("\\.").lastOption.getOrElse(typeFullName)
    typeFullName match {
      case t if t.matches(".*(<\\w+>)$") => super.createCallFromIdentifierTypeFullName(typeFullName, callName)
      case t if t.matches(".*\\.<(member|returnValue|indexAccess)>(\\(.*\\))?") =>
        super.createCallFromIdentifierTypeFullName(typeFullName, callName)
      case t if isConstructor(tName) =>
        Seq(t, callName).mkString(pathSep)
      case _ => super.createCallFromIdentifierTypeFullName(typeFullName, callName)
    }
  }

  override protected def postSetTypeInformation(): Unit = {
    super.postSetTypeInformation()
    cu.typeDecl
      .map(t => t -> t.inheritsFromTypeFullName.partition(itf => symbolTable.contains(LocalVar(itf))))
      .foreach { case (t, (identifierTypes, otherTypes)) =>
        val existingTypes = (identifierTypes ++ otherTypes).distinct
        val resolvedTypes = identifierTypes.map(LocalVar.apply).flatMap(symbolTable.get)
        if (existingTypes != resolvedTypes && resolvedTypes.nonEmpty) {
          builder.setNodeProperty(t, PropertyNames.InheritsFromTypeFullName, resolvedTypes)
        }
      }
  }

  override def prepopulateSymbolTable(): Unit = {
    cu.ast.isMethodRef.where(_.astSiblings.isIdentifier.nameExact("classmethod")).referencedMethod.foreach {
      classMethod =>
        classMethod.parameter
          .nameExact("cls")
          .foreach { cls =>
            val clsPath = classMethod.typeDecl.fullName.toSet
            symbolTable.put(LocalVar(cls.name), clsPath)
            if (cls.typeFullName == Defines.Any)
              builder.setNodeProperty(cls, PropertyNames.DynamicTypeHintFullName, clsPath.toSeq)
          }
    }
    super.prepopulateSymbolTable()
  }

  override protected def visitIdentifierAssignedToTypeRef(i: Identifier, t: TypeRef, rec: Option[String]): Set[String] =
    t.typ.referencedTypeDecl
      .map(_.fullName.stripSuffix("<meta>"))
      .map(td => symbolTable.append(CallAlias(i.name, rec), Set(td)))
      .headOption
      .getOrElse(super.visitIdentifierAssignedToTypeRef(i, t, rec))

  override protected def handlePotentialFunctionPointer(
    funcPtr: Expression,
    baseTypes: Set[String],
    funcName: String,
    baseName: Option[String]
  ): Unit = {
    if (funcName != Constants.moduleName)
      super.handlePotentialFunctionPointer(funcPtr, baseTypes, funcName, baseName)
  }

  override protected def getIndexAccessTypes(ia: Call): Set[String] = {
    ia.argument.argumentIndex(1).isCall.headOption match {
      case Some(c) => getTypesFromCall(c).map(x => s"$x$pathSep${XTypeRecovery.DummyIndexAccess}")
      case _       => super.getIndexAccessTypes(ia)
    }
  }

}
