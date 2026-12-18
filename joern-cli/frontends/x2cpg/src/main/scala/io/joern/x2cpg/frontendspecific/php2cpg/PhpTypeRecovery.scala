package io.joern.x2cpg.frontendspecific.php2cpg

import io.joern.x2cpg.Defines
import io.joern.x2cpg.passes.frontend.*
import io.joern.x2cpg.passes.frontend.XTypeRecovery.AllNodeTypesFromNodeExt
import io.shiftleft.codepropertygraph.generated.nodes.*
import io.shiftleft.codepropertygraph.generated.{Cpg, DispatchTypes, EdgeTypes, ModifierTypes, Operators, PropertyNames}
import io.shiftleft.passes.{CpgPass, CpgPassBase}
import io.shiftleft.semanticcpg.language.*
import io.shiftleft.semanticcpg.language.operatorextension.OpNodes
import io.shiftleft.semanticcpg.language.operatorextension.OpNodes.{Assignment, FieldAccess}
import io.shiftleft.codepropertygraph.generated.DiffGraphBuilder

import scala.collection.concurrent.TrieMap
import scala.collection.mutable

class PhpTypeRecoveryPassGenerator(cpg: Cpg, config: XTypeRecoveryConfig = XTypeRecoveryConfig(iterations = 3))
    extends XTypeRecoveryPassGenerator[NamespaceBlock](cpg, config) {

  private val evidence = new PhpTypeEvidence

  override def generate(): List[CpgPassBase] = {
    val recovery = super.generate().flatMap {
      case pass: PhpTypeRecovery => List(pass, pass.publishTypes)
      case pass                  => List(pass)
    }
    if (recovery.isEmpty) recovery
    else
      recovery :+ new PhpTypeRecovery(
        cpg,
        new XTypeRecoveryState(config),
        config.iterations - 1,
        evidence,
        finalizeCalls = true
      )
  }

  override protected def generateRecoveryPass(
    state: XTypeRecoveryState,
    iteration: Int
  ): XTypeRecovery[NamespaceBlock] =
    new PhpTypeRecovery(cpg, state, iteration, evidence)
}

/** Preserve input types separately from per-iteration inference so derived types can be retracted. */
private class PhpTypeEvidence {
  private case class InputTypes(fullName: String, hints: Seq[String], known: Set[String])

  // Accessed by the publication pass only. Workers read the immutable snapshot between publications.
  private var inputs             = Map.empty[StoredNode, InputTypes]
  private var previouslyInferred = Set.empty[StoredNode]

  def inputTypes(node: StoredNode): Set[String] =
    inputs.get(node).fold(node.getKnownTypes)(_.known)

  def publish(writes: Map[StoredNode, Set[String]], builder: DiffGraphBuilder): Unit = {
    val affected = previouslyInferred ++ writes.keySet
    val ordered  = affected.toList.sortBy(_.id())
    ordered.foreach { node =>
      val input = inputs.getOrElse(
        node,
        InputTypes(
          node.property(PropertyNames.TypeFullName),
          node.property(PropertyNames.DynamicTypeHintFullName),
          node.getKnownTypes
        )
      )
      inputs = inputs.updated(node, input)
      val inferred          = writes.getOrElse(node, Set.empty)
      val candidates        = input.known ++ inferred
      val (fullName, hints) = node match {
        case _: MethodReturn =>
          val declared = input.fullName
          val fullName =
            if (
              declared == Defines.Any && candidates.sizeIs == 1 &&
              !candidates.exists(typeName => typeName == "mixed" || XTypeRecovery.isDummyType(typeName))
            )
              candidates.head
            else declared
          (fullName, (input.hints.toSet ++ inferred).toList.sorted)
        case _ if inferred.isEmpty       => (input.fullName, input.hints)
        case _ if candidates.sizeIs == 1 => (candidates.head, Seq.empty)
        case _                           => (input.fullName, candidates.toList.sorted)
      }
      if (node.property(PropertyNames.TypeFullName) != fullName)
        builder.setNodeProperty(node, PropertyNames.TypeFullName, fullName)
      if (node.property(PropertyNames.DynamicTypeHintFullName) != hints)
        builder.setNodeProperty(node, PropertyNames.DynamicTypeHintFullName, hints)
    }
    previouslyInferred = writes.keySet
  }
}

private class PhpTypeRecovery(
  cpg: Cpg,
  state: XTypeRecoveryState,
  iteration: Int,
  evidence: PhpTypeEvidence,
  finalizeCalls: Boolean = false
) extends XTypeRecovery[NamespaceBlock](cpg, state, iteration) {
  private val writes = TrieMap.empty[StoredNode, Set[String]]

  // Workers read the last complete graph snapshot. Replace the inferred evidence at the barrier.
  def publishTypes: CpgPass = new CpgPass(cpg) {
    override def run(builder: DiffGraphBuilder): Unit = {
      evidence.publish(writes.readOnlySnapshot().toMap, builder)
      writes.clear()
    }
  }

  override def compilationUnits: Iterator[NamespaceBlock] = cpg.file.namespaceBlock.iterator

  override def generateRecoveryForCompilationUnitTask(
    unit: NamespaceBlock,
    builder: DiffGraphBuilder
  ): RecoverForPhpFile =
    new RecoverForPhpFile(
      cpg,
      unit,
      builder,
      state,
      evidence,
      finalizeCalls,
      (node, types) => {
        writes.updateWith(node)(previous => Some(previous.getOrElse(Set.empty) ++ types))
      }
    )

  override def runOnPart(builder: DiffGraphBuilder, part: NamespaceBlock): Unit = {
    val task = generateRecoveryForCompilationUnitTask(part, builder)
    if (finalizeCalls) task.finalizeDynamicCalls() else task.run()
  }
}

private class RecoverForPhpFile(
  cpg: Cpg,
  cu: NamespaceBlock,
  builder: DiffGraphBuilder,
  state: XTypeRecoveryState,
  evidence: PhpTypeEvidence,
  finalizeCalls: Boolean,
  collectTypes: (StoredNode, Set[String]) => Unit
) extends RecoverForXCompilationUnit[NamespaceBlock](cpg, cu, builder, state) {
  // A PHP bare variable is local even when the class declares an identically named property.
  override protected def isFieldUncached(identifier: Identifier): Boolean = false

  override protected def storeDefaultTypeInfo(node: StoredNode, types: Seq[String]): Unit = node match {
    case _: Member | _: Identifier | _: Local => ()
    case _                                    => super.storeDefaultTypeInfo(node, types)
  }

  override protected def setTypeFromTypeHints(node: StoredNode): Unit = node match {
    case _: MethodReturn => ()
    case _               => super.setTypeFromTypeHints(node)
  }

  private def scopedIdentifier(identifier: Identifier): Option[String] =
    identifier._containsIn.collectAll[Method].headOption.map(method => s"${method.id()}:${identifier.name}")

  override protected def fromNodeToLocalKey(node: AstNode): Option[LocalKey] = node match {
    case identifier: Identifier       => scopedIdentifier(identifier).map(LocalVar(_))
    case parameter: MethodParameterIn => Some(LocalVar(s"${parameter.method.id()}:${parameter.name}"))
    case local: Local => local.method.headOption.map(method => LocalVar(s"${method.id()}:${local.name}"))
    case call: Call if call.dispatchType == DispatchTypes.DYNAMIC_DISPATCH =>
      // A dynamic call's type evidence belongs to its receiver, never a same-named function.
      call.receiver.headOption match {
        case Some(receiver: Identifier) =>
          scopedIdentifier(receiver).map(key => CallAlias(call.name, Some(key)))
        case Some(field: Call) if field.name == Operators.fieldAccess =>
          Some(CallAlias(call.name, Some(s"field:${field.id()}")))
        case _ => super.fromNodeToLocalKey(call)
      }
    case _ => super.fromNodeToLocalKey(node)
  }

  override protected def allowUnqualifiedCallAlias(call: Call): Boolean = call.receiver.isEmpty

  // Resolve property receivers after every compilation unit has published its evidence.
  override protected def setTypeInformationForFieldAccessReceiver(receiver: Call): Unit = ()

  override protected def prepopulateSymbolTableEntry(node: AstNode): Unit = node match {
    case _: Identifier | _: Local => symbolTable.append(node, evidence.inputTypes(node))
    case call: Call               =>
      call.methodFullName match {
        case Operators.alloc =>
          val allocRecv = call.code.takeWhile(_ != '.')
          symbolTable.append(CallAlias(allocRecv), Set(call.typeFullName))
          symbolTable.append(LocalVar(allocRecv), Set(call.typeFullName))
        case s"<operator>.$_" =>
        case _                => symbolTable.append(call, (call.methodFullName +: call.dynamicTypeHintFullName).toSet)
      }
    case _ => super.prepopulateSymbolTableEntry(node)
  }

  protected val methodTypesTable = mutable.Map[Method, mutable.HashSet[String]]()

  override val pathSep: String = "."

  override def hasTypes(node: AstNode): Boolean = {
    node match {
      case x: Call => !XTypeRecovery.unknownTypePattern.matches(x.methodFullName)
      case _       => super.hasTypes(node)
    }
  }

  override def isConstructor(c: Call): Boolean =
    isConstructor(c.name) && c.code.endsWith(")")

  override protected def isConstructor(name: String): Boolean =
    !name.isBlank && name.charAt(0).isUpper

  override def assignments: Iterator[Assignment] =
    cu.ast.isCall.nameExact(Operators.assignment).cast[Assignment]

  // Literals are input facts. Replay them when rebuilding an iteration's inferred evidence.
  override protected def visitAssignmentArguments(args: List[AstNode]): Set[String] = args match {
    case List(identifier: Identifier, literal: Literal) => visitIdentifierAssignedToLiteral(identifier, literal)
    case List(call: Call, literal: Literal)             => visitCallAssignedToLiteral(call, literal)
    case List(identifier: Identifier, _)                =>
      val types = super.visitAssignmentArguments(args)
      if (types.isEmpty) associateTypes(identifier, Set("mixed")) else types
    case _ => super.visitAssignmentArguments(args)
  }

  protected def unresolvedDynamicCalls: Iterator[Call] = cu.ast.isCall
    .filter(_.dispatchType == DispatchTypes.DYNAMIC_DISPATCH)
    .filter(_.methodFullName.startsWith(Defines.UnresolvedNamespace))

  override protected def postSetTypeInformation(): Unit = {
    (cu.ast.isIdentifier ++ cu.ast.isLocal).foreach { node =>
      val types = symbolTable.get(node)
      if (state.enableDummyTypesForThisIteration || types.exists(typeName => !XTypeRecovery.isDummyType(typeName)))
        collectTypes(node, types)
    }
  }

  def finalizeDynamicCalls(): Unit =
    unresolvedDynamicCalls.foreach { call =>
      if (!literalMethodName.matches(call.name))
        builder.setNodeProperty(call, PropertyNames.DynamicTypeHintFullName, Seq.empty)
      else if (usesPropertyReceiver(call)) resolvePropertyCall(call)
      else visitUnresolvedDynamicCall(call)
    }

  override protected def visitIdentifierAssignedToConstructor(identifier: Identifier, call: Call): Set[String] = {
    val allocRecv        = call.code.takeWhile(_ != '.')
    val constructorPaths = symbolTable.get(CallAlias(allocRecv))
    associateTypes(identifier, constructorPaths)
  }

  override protected def visitIdentifierAssignedToCallRetVal(identifier: Identifier, call: Call): Set[String] = {

    if (call.dispatchType == DispatchTypes.DYNAMIC_DISPATCH || isArrayInitializer(call)) {
      associateTypes(identifier, getTypesFromCall(call))
    } else if (symbolTable.contains(call)) {
      val callReturns = methodReturnValues(symbolTable.get(call).toSeq)
      associateTypes(identifier, callReturns)
    } else if (call.receiver.nonEmpty) {
      val callFullNames = (call.receiver.headOption match {
        case Some(i: Identifier) if symbolTable.contains(i)                 => symbolTable.get(i)
        case Some(i: Identifier) if symbolTable.contains(CallAlias(i.name)) => symbolTable.get(CallAlias(i.name))
        case _                                                              => Set.empty
      }).map(_.concat(s"$pathSep${call.name}")).toSeq
      val callReturns = methodReturnValues(callFullNames)
      associateTypes(identifier, callReturns)
    } else {
      /* CPG may already contain type info for this method (globally, outside of compilation)
       * unit. If not, use dummy return value.
       */
      val rs = methodReturnValues(Seq(call.methodFullName))
      if (rs.isEmpty) associateTypes(identifier, Set(s"${call.name}$pathSep${XTypeRecovery.DummyReturnType}"))
      else associateTypes(identifier, rs)
    }
  }

  override protected def visitReturns(ret: Return): Unit = {
    /* A bug in XTypeRecovery mishandles functions that have multiple return
     * statements. We add a new "symbol table" (methodTypesTable) for method
     * return types as they get collected across the multiple return statements
     * for a single function.
     */
    val method        = ret.method
    val declaredTypes = evidence.inputTypes(method.methodReturn)
    val existingTypes = mutable.HashSet.from(declaredTypes)
    existingTypes.addAll(methodTypesTable.getOrElse(method, mutable.HashSet()))

    def appendDummyReturn(name: String, xs: Set[String]) = xs.map {
      case fn if fn.endsWith(XTypeRecovery.DummyReturnType) => fn
      case typeName => Seq(typeName, name, XTypeRecovery.DummyReturnType).mkString(pathSep)
    }

    def extractTypes(xs: List[CfgNode]): Set[String] = xs match {
      case ::(head: Literal, Nil) if head.typeFullName != "ANY" =>
        Set(head.typeFullName)
      case (head: Call) :: _ if head.name == Operators.fieldAccess =>
        getFieldLoadTypes(head.asInstanceOf[FieldAccess])
      case (head: Call) :: _ if head.dispatchType == DispatchTypes.DYNAMIC_DISPATCH =>
        getTypesFromCall(head)
      case (head: Call) :: _ if symbolTable.contains(head) =>
        methodReturnValues(symbolTable.get(head).toSeq)
      case (head: Call) :: _ if head.receiver.headOption.exists(symbolTable.contains) =>
        val candidates = symbolTable.get(head.receiver.head).map(typeName => s"$typeName$pathSep${head.name}")
        methodReturnValues(candidates.toSeq)
      case ::(identifier: Identifier, Nil) if symbolTable.contains(identifier) =>
        symbolTable.get(identifier)
      case (head: Call) :: _ =>
        val callees = appendDummyReturn(head.name, extractTypes(head.argument.l))
        symbolTable.append(head, callees)
      case _ => Set.empty
    }
    val returnTypes = extractTypes(ret.argumentOut.cast[CfgNode].l)
    val usableTypes = returnTypes.filterNot(_.startsWith(Defines.UnresolvedNamespace))
    if (declaredTypes.isEmpty) {
      existingTypes.addAll(usableTypes)
      if (usableTypes.isEmpty || usableTypes.size != returnTypes.size) existingTypes.add("mixed")
    } else {
      // A return declaration supplies a bound even where a body expression cannot be inferred.
      existingTypes.addAll(
        usableTypes.filterNot(typeName => typeName == "mixed" || XTypeRecovery.isDummyType(typeName))
      )
    }

    /* Check whether method return is already known, and if so, remove dummy value */
    val saveTypes = existingTypes.filterNot { typeName =>
      if (typeName.startsWith(Defines.UnresolvedNamespace)) {
        true
      } else if (typeName.endsWith(XTypeRecovery.DummyReturnType)) {
        if (typeName.contains("<metaclass>")) {
          typeName.split("<metaclass>").toList.reverse match {
            case methodNameWithReturn :: className :: Nil =>
              val methodName     = methodNameWithReturn.split("\\.").dropRight(1).mkString(".")
              val methodFullName = s"$className<metaclass>$methodName"
              val methodReturns  =
                methodReturnValues(Seq(methodFullName)).filterNot(_.endsWith(s"${XTypeRecovery.DummyReturnType}"))
              methodReturns.nonEmpty
            case _ => false
          }
        } else {
          typeName.split(s"\\$pathSep").toList.reverse match {
            case _ :: methodFullName :: Nil =>
              val methodReturns = methodReturnValues(Seq(methodFullName))
                .filterNot(_.endsWith(s"${XTypeRecovery.DummyReturnType}"))
              methodReturns.nonEmpty
            case _ :: methodName :: typeFullName =>
              val methodFullName = Seq(s"${typeFullName.mkString(pathSep)}$pathSep$methodName")
              val methodReturns  = methodReturnValues(methodFullName)
                .filterNot(_.endsWith(s"${XTypeRecovery.DummyReturnType}"))
              methodReturns.nonEmpty
            case _ => false
          }
        }
      } else {
        false
      }
    }
    methodTypesTable.update(method, saveTypes)
    collectTypes(ret.method.methodReturn, saveTypes.toSet)
  }

  override protected def associateTypes(symbol: LocalVar, fa: FieldAccess, types: Set[String]): Set[String] = {
    propertyMember(fa).foreach { member =>
      // PHP checks a declared property type before storing the value.
      val assignedTypes =
        if (evidence.inputTypes(member).nonEmpty) types - "mixed"
        else if (types.isEmpty) Set("mixed")
        else types
      collectTypes(member, assignedTypes)
    }
    types
  }

  override protected def getFieldParents(fa: FieldAccess): Set[String] =
    propertyMember(fa).map(_.typeDecl.fullName).toSet

  private def isArrayInitializer(call: Call): Boolean =
    call.methodFullName == "array" && call.typeFullName == "array"

  override protected def getTypesFromCall(call: Call): Set[String] = call.name match {
    case Operators.fieldAccess         => getFieldLoadTypes(call.asInstanceOf[FieldAccess])
    case Operators.indexAccess         => getIndexAccessTypes(call)
    case _ if isArrayInitializer(call) => Set(call.typeFullName)
    case _
        if call.dispatchType == DispatchTypes.DYNAMIC_DISPATCH &&
          call.methodFullName.startsWith(Defines.UnresolvedNamespace) =>
      val types = receiverTypes(call)
      if (types.isEmpty) Set("mixed")
      else
        types.flatMap { receiverType =>
          instanceMethodTarget(call, receiverType).map(methodReturnTypes).getOrElse(Set("mixed"))
        }
    case _ => methodReturnValues(Seq(call.methodFullName))
  }

  override protected def getFieldLoadTypes(access: FieldAccess): Set[String] = propertyTypes(access)

  override protected def indexAccessToCollectionVar(call: Call): Option[CollectionVar] = {
    def collectionName(base: CfgNode): Option[String] = base match {
      case identifier: Identifier                               => scopedIdentifier(identifier)
      case access: Call if access.name == Operators.indexAccess =>
        indexAccessToCollectionVar(access).map(slot => s"${slot.identifier}[${slot.idx}]")
      case access: Call if access.name == Operators.fieldAccess =>
        for {
          receiver <- access.argumentOption(1).collect {
            case receiver: Identifier if receiver.code == "$this" => receiver
          }
          field <- literalProperty(access.asInstanceOf[FieldAccess])
          name  <- scopedIdentifier(receiver)
        } yield s"$name$pathSep${field.canonicalName}"
      case _ => None
    }

    call.argumentOut.cast[CfgNode].l match {
      case List(base, key: Literal)    => collectionName(base).map(name => CollectionVar(name, key.code))
      case List(base, key: Identifier) => collectionName(base).map(name => CollectionVar(name, key.code))
      case _                           => None
    }
  }

  override protected def getIndexAccessTypes(call: Call): Set[String] =
    indexAccessToCollectionVar(call).map(slot => symbolTable.get(slot)).getOrElse(Set.empty)

  override protected def assignTypesToCall(call: Call, types: Set[String]): Set[String] =
    if (call.name == Operators.fieldAccess) {
      val access = call.asInstanceOf[FieldAccess]
      associateTypes(LocalVar(getFieldName(access)), access, types)
    } else super.assignTypesToCall(call, types)

  private def isTrait(decl: TypeDecl): Boolean = decl.code.startsWith("trait ")

  private def isInterface(decl: TypeDecl): Boolean = decl.code.startsWith("interface ")

  private def inheritanceChain(decl: TypeDecl): Iterator[TypeDecl] =
    Iterator.single(decl) ++ decl.start
      .repeat(_.baseTypeDecl.filter(parent => !isTrait(parent) && isInterface(parent) == isInterface(decl)))(
        _.emitAllButFirst.dedup
      )

  private def usedTraits(decl: TypeDecl): Iterator[TypeDecl] = decl.baseTypeDecl.filter(isTrait)

  private def declaredMethods(decl: TypeDecl, name: String): List[Method] =
    decl.start.method.isExternal(false).filter(_.name.equalsIgnoreCase(name)).l

  private def hasModifier(method: Method, visibility: String): Boolean =
    method.modifier.modifierTypeExact(visibility).nonEmpty

  private val literalMethodName = """[a-zA-Z_\x80-\x{10ffff}][a-zA-Z_0-9\x80-\x{10ffff}]*""".r

  private def hasTraitAdaptation(decl: TypeDecl, name: String): Boolean =
    decl.astChildren
      .collectAll[Unknown]
      .filter(_.parserTypeName == "PhpTraitUseStmt")
      .astChildren
      .isFieldIdentifier
      .exists(_.canonicalName.equalsIgnoreCase(name))

  /** An affected trait method cannot be selected until its adaptations are modeled. */
  private def effectiveMethods(owner: TypeDecl, name: String): Option[List[Method]] = {
    def lookup(decl: TypeDecl, visited: Set[Long]): Option[List[Method]] =
      if (visited(decl.id())) Some(Nil)
      else {
        val direct =
          declaredMethods(decl, name).filterNot(method => isTrait(decl) && hasModifier(method, ModifierTypes.ABSTRACT))
        if (direct.nonEmpty) Some(direct)
        else if (hasTraitAdaptation(decl, name)) None
        else {
          val branches = usedTraits(decl).map(parent => lookup(parent, visited + decl.id())).l
          Option.when(branches.forall(_.isDefined))(branches.flatten.flatten.distinct)
        }
      }

    lookup(owner, Set.empty)
  }

  private def lexicalType(call: Call): Option[TypeDecl] = Option(call.method).flatMap(_.typeDecl)

  private def instanceMethodTarget(call: Call, receiverType: String): Option[String] = {
    val lexical = lexicalType(call)

    // A trait body is shared by its adopting classes and cannot identify which one owns the caller.
    def inDeclaringScope(owner: TypeDecl): Boolean = lexical.contains(owner)

    def accessible(owner: TypeDecl, method: Method): Boolean =
      if (hasModifier(method, ModifierTypes.PRIVATE)) inDeclaringScope(owner)
      else if (hasModifier(method, ModifierTypes.PROTECTED))
        inDeclaringScope(owner) || lexical.exists { scope =>
          inheritanceChain(scope).contains(owner) || inheritanceChain(owner).contains(scope)
        }
      else true

    val fallback = Option.unless(call.receiver.isIdentifier.nameExact("this").nonEmpty) {
      s"$receiverType$pathSep${call.name}"
    }

    def lookup(receiver: TypeDecl): Option[String] = {
      val hierarchy = inheritanceChain(receiver).l
      // A private method is bound in its lexical class even if a child declares the same name.
      val scoped = hierarchy.iterator.filter(inDeclaringScope).map { owner =>
        effectiveMethods(owner, call.name).map(_.filter(hasModifier(_, ModifierTypes.PRIVATE)).map(owner -> _))
      }
      val ordinary = hierarchy.iterator.map(owner => effectiveMethods(owner, call.name).map(_.map(owner -> _)))
      // An unmodeled adaptation (None) blocks lookup in more distant parents.
      val targets = (scoped ++ ordinary).find(_.forall(_.nonEmpty)).getOrElse(Some(Nil))

      targets match {
        case Some((owner, method) :: Nil) if accessible(owner, method) => Some(method.fullName)
        case Some(Nil) if hierarchy.forall(owner => effectiveMethods(owner, "__call").contains(Nil)) => fallback
        // A failed visibility check may invoke __call. The original method's return type is not evidence.
        case _ => None
      }
    }

    if (receiverType == "mixed" || !literalMethodName.matches(call.name)) None
    else
      cpg.typeDecl.fullNameExact(receiverType).isExternal(false).l.map(lookup).distinct match {
        case target :: Nil => target
        case Nil           => fallback
        case _             => None
      }
  }

  private def methodReturnTypes(target: String): Set[String] = {
    val returns = cpg.method
      .fullNameExact(target)
      .methodReturn
      .flatMap(result => result.typeFullName +: result.dynamicTypeHintFullName)
      .filterNot(typeName => typeName == Defines.Any || typeName.endsWith("alloc.<init>"))
      .toSet

    if (returns.nonEmpty) returns
    else if (target.endsWith(XTypeRecovery.DummyReturnType)) Set(target)
    else Set(s"$target$pathSep${XTypeRecovery.DummyReturnType}")
  }

  override protected def methodReturnValues(methodFullNames: Seq[String]): Set[String] =
    methodFullNames.iterator.flatMap(methodReturnTypes).toSet

  private val nonObjectTypes = Set(
    "array",
    "bool",
    "callable",
    "false",
    "float",
    "int",
    "iterable",
    "mixed",
    "never",
    "object",
    "parent",
    "resource",
    "self",
    "static",
    "string",
    "this",
    "true",
    "void"
  )

  private def nonNullTypes(types: Set[String]): Set[String] =
    types.flatMap(_.stripPrefix("?").split("\\|")).filterNot(_.equalsIgnoreCase("null"))

  private def singleObjectType(types: Set[String]): Option[String] = {
    val concrete = nonNullTypes(types)

    concrete.toList match {
      case typeName :: Nil
          if typeName.nonEmpty && !XTypeRecovery.isDummyType(typeName) && !typeName.contains('&') &&
            !nonObjectTypes.exists(_.equalsIgnoreCase(typeName)) =>
        Some(typeName)
      case _ => None
    }
  }

  private def literalProperty(access: FieldAccess): Option[FieldIdentifier] =
    access.fieldIdentifier.find(identifier => identifier.code == identifier.canonicalName)

  private def propertyMember(access: FieldAccess): Option[Member] = {
    val enclosingClass = lexicalType(access).map(_.fullName)
    val ownerType      = access.argumentOption(1).flatMap {
      case receiver: Identifier if receiver.name == "this"          => enclosingClass
      case receiver: Identifier                                     => singleObjectType(typesForReceiver(receiver))
      case receiver: Call if receiver.name == Operators.fieldAccess =>
        singleObjectType(propertyTypes(receiver.asInstanceOf[FieldAccess]))
      case receiver: Call if usesPropertyReceiver(receiver) => singleObjectType(getTypesFromCall(receiver))
      case receiver                                         => singleObjectType(receiver.getKnownTypes)
    }

    @scala.annotation.tailrec
    def nearestMember(decls: List[TypeDecl], name: String, visited: Set[Long] = Set.empty): Option[Member] = {
      val level   = decls.distinct.filterNot(decl => visited(decl.id()))
      val members = level.iterator.member
        .nameExact(name)
        .filter(member =>
          enclosingClass.contains(member.typeDecl.fullName) ||
            member.modifier.modifierTypeExact(ModifierTypes.PRIVATE).isEmpty
        )
        .l
      members match {
        case member :: Nil         => Some(member)
        case Nil if level.nonEmpty => nearestMember(level.iterator.baseTypeDecl.l, name, visited ++ level.map(_.id()))
        case _                     => None
      }
    }

    for {
      field  <- literalProperty(access)
      owner  <- ownerType
      member <- nearestMember(cpg.typeDecl.fullNameExact(owner).l, field.canonicalName)
    } yield member
  }

  private def propertyTypes(access: FieldAccess): Set[String] =
    propertyMember(access).map(_.getKnownTypes).getOrElse(Set.empty)

  @scala.annotation.tailrec
  private def usesPropertyReceiver(call: Call): Boolean =
    call.receiver.headOption match {
      case Some(receiver: Call) if receiver.name == Operators.fieldAccess => true
      case Some(receiver: Call)                                           => usesPropertyReceiver(receiver)
      case _                                                              => false
    }

  private def typesForReceiver(receiver: Identifier): Set[String] =
    if (finalizeCalls) receiver.getKnownTypes
    else evidence.inputTypes(receiver) ++ symbolTable.get(receiver)

  private def receiverTypes(call: Call): Set[String] = {
    call.receiver.headOption.fold(Set.empty[String]) {
      case field: Call if field.name == Operators.fieldAccess =>
        nonNullTypes(propertyTypes(field.asInstanceOf[FieldAccess]))
      case receiver: Identifier if receiver.name == "this" => lexicalType(call).map(_.fullName).toSet
      case receiver: Identifier                            => nonNullTypes(typesForReceiver(receiver))
      case receiver: Call                                  => nonNullTypes(getTypesFromCall(receiver))
      case _                                               => Set.empty
    }
  }

  private def publishResolvedTarget(call: Call, target: String): Unit = {
    call.outE(EdgeTypes.CALL).foreach { edge =>
      edge.dst match {
        case method: Method if method.fullName.startsWith(Defines.UnresolvedNamespace) => builder.removeEdge(edge)
        case _                                                                         => ()
      }
    }
    builder.setNodeProperty(call, PropertyNames.MethodFullName, target)
    builder.setNodeProperty(call, PropertyNames.DynamicTypeHintFullName, Seq(target))
    singleObjectType(methodReturnTypes(target)).foreach { returnType =>
      builder.setNodeProperty(call, PropertyNames.TypeFullName, returnType)
    }
  }

  private def resolveInstanceCall(call: Call, receiverType: String): Option[String] =
    instanceMethodTarget(call, receiverType) match {
      case Some(target) =>
        publishResolvedTarget(call, target)
        Some(target)
      case None =>
        builder.setNodeProperty(call, PropertyNames.DynamicTypeHintFullName, Seq.empty)
        None
    }

  private def resolvePropertyCall(call: Call): Unit = {
    singleObjectType(receiverTypes(call)) match {
      case Some(receiverType) =>
        call.receiver.isCall.nameExact(Operators.fieldAccess).foreach { field =>
          builder.setNodeProperty(field, PropertyNames.TypeFullName, receiverType)
        }
        resolveInstanceCall(call, receiverType)
      case None =>
        builder.setNodeProperty(call, PropertyNames.DynamicTypeHintFullName, Seq.empty)
    }
  }

  /* If we know the type of the method's first parameter, use that to determine the method scope.
   *
   * TODO: Are there methods / instances where this doesn't work? Static methods?
   * TODO: What if the first parameter could take multiple types?
   */
  private def visitUnresolvedDynamicCall(c: Call): Option[String] = {

    def setNodeFullName(tgt: CfgNode, newFullName: String): Option[String] = {
      if (tgt.isCall) builder.setNodeProperty(tgt, PropertyNames.MethodFullName, newFullName)
      builder.setNodeProperty(tgt, PropertyNames.TypeFullName, s"$newFullName$pathSep${XTypeRecovery.DummyReturnType}")
      builder.setNodeProperty(tgt, PropertyNames.DynamicTypeHintFullName, Seq.empty)
      Option(newFullName)
    }

    def setFromKnownTypes(i: CfgNode, tgt: CfgNode): Option[String] = {
      nonNullTypes(i.getKnownTypes).toList match {
        case typeName :: Nil if typeName != "mixed" && !typeName.contains('&') =>
          if (finalizeCalls && i.isIdentifier && singleObjectType(Set(typeName)).nonEmpty)
            resolveInstanceCall(c, typeName)
          else setNodeFullName(tgt, s"$typeName$pathSep${c.name}")
        case _ =>
          // Drop a speculative callee collected before the receiver became ambiguous.
          builder.setNodeProperty(c, PropertyNames.DynamicTypeHintFullName, Seq.empty)
          None
      }
    }

    c.receiver.headOption.flatMap {
      case rc: Call if rc.methodFullName.startsWith("<operator") =>
        None // ignore operators
      case rc: Call if rc.methodFullName.startsWith(Defines.UnresolvedNamespace) =>
        val types = receiverTypes(c)
        singleObjectType(types) match {
          case Some(receiverType)                                                => resolveInstanceCall(c, receiverType)
          case None if types.nonEmpty && types.forall(XTypeRecovery.isDummyType) =>
            // Preserve the synthetic call path for opaque chains.
            visitUnresolvedDynamicCall(rc).flatMap { receiverTarget =>
              setNodeFullName(c, s"$receiverTarget$pathSep${c.name}")
            }
          case None =>
            builder.setNodeProperty(c, PropertyNames.DynamicTypeHintFullName, Seq.empty)
            None
        }
      case receiver: Identifier if receiver.name == "this" =>
        singleObjectType(receiverTypes(c)).flatMap(resolveInstanceCall(c, _))
      case p: Identifier => setFromKnownTypes(p, c)
      case rc: Call      => setFromKnownTypes(rc, c)
      case _             => None
    }
  }
}
