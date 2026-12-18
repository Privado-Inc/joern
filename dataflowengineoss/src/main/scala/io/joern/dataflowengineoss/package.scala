package io.joern

import io.shiftleft.codepropertygraph.generated.Operators
import io.shiftleft.codepropertygraph.generated.nodes.{
  CfgNode,
  Declaration,
  Expression,
  Identifier,
  Literal,
  Local,
  Method,
  MethodRef
}
import io.shiftleft.semanticcpg.language.*
import io.shiftleft.semanticcpg.language.operatorextension.OpNodes.Assignment
import io.shiftleft.semanticcpg.utils.MemberAccess.isFieldAccess

import scala.collection.mutable

package object dataflowengineoss {

  /** Returns the target of an assignment involving [[lit]], if the assignment is found inside a module method.
    *
    * @param lit
    *   the literal to appear on the RHS of the assignment
    * @param recursive
    *   should [[lit]] be the sole RHS (false) or can it be an arbitrarily nested sub-expression (true)
    * @return
    *   the LHS of the assignment
    */
  @scala.annotation.nowarn("cat=deprecation")
  def globalFromLiteral(lit: Literal, recursive: Boolean = true): Iterator[Expression] = {

    /** Frontends often create three-address code representations of compound literals, e.g. in pysrc2cpg the dictionary
      * literal `{"x": y}` is lowered as a block `{tmp0 = {}; tmp0["x"] = y; tmp0}`.
      *
      * In an assignment `foo = {"x": "y"}`, if [[lit]] is "y", we don't want to pick the intermediate assignment
      * `tmp0["x"] = "y"`, since `tmp0` is never a global/module-level variable. Instead, we want to pick `foo`.
      */
    def skipLowLevelAssignments(assignments: Iterator[Assignment]): Iterator[Assignment] = {
      assignments.repeat(_.parentBlock.inCall.isAssignment)(_.emit).lastOption.fold(assignments)(_.iterator)
    }

    lit.start
      .where(_.method.isModule)
      .flatMap(t => if (recursive) t.inAssignment else skipLowLevelAssignments(t.inCall.isAssignment))
      .target
  }

  def identifierToFirstUsages(node: Identifier): List[Identifier] =
    node.refsTo.flatMap(firstIdentifierFromCapturedScopes).l

  def firstIdentifierFromCapturedScopes(declaration: Declaration): List[Identifier] =
    declaration.closureBinding.flatMap { binding =>
      binding._captureIn.collectAll[MethodRef].referencedMethod.flatMap { method =>
        val capturedLocal = binding.closureBindingId.flatMap { id =>
          method.local.find(_.closureBindingId.contains(id))
        }
        capturedLocal match {
          case Some(local) => firstUsesOfCapturedLocal(local, method)
          case None        =>
            // Some frontends do not represent the capture with a local linked to the binding.
            method.ast.isIdentifier.nameExact(declaration.name).sortBy(sourcePosition).headOption.toList
        }
      }
    }.l

  private def firstUsesOfCapturedLocal(local: Local, method: Method): List[Identifier] = {
    val references = local._refIn.collectAll[Identifier].l
    if (references.isEmpty) {
      // An intermediate closure can capture the local only to pass it on to a nested closure.
      firstIdentifierFromCapturedScopes(local)
    } else {
      val writes = references.flatMap { reference =>
        reference.inCall
          .nameExact(Operators.assignment)
          .where(_.argument(1).filter(_ == reference))
          .map(assignment => (reference, assignment))
      }
      val writeTargets    = writes.iterator.map(_._1).toSet
      val reads           = references.filterNot(writeTargets.contains)
      val readsByPosition = reads
        .filter(read => read.lineNumber.nonEmpty && read.columnNumber.nonEmpty)
        .groupBy(sourcePosition)

      def sameRead(read: Identifier): List[Identifier] =
        readsByPosition.getOrElse(sourcePosition(read), List(read))

      val pending = mutable.ArrayDeque.from(method.cfgNext)
      if (pending.isEmpty) {
        references.sortBy(sourcePosition).headOption.filterNot(writeTargets.contains).toList.flatMap(sameRead)
      } else {
        val readNodes  = reads.toSet
        val overwrites = writes.iterator.map { case (_, assignment) => assignment: CfgNode }.toSet
        val visited    = mutable.HashSet.empty[CfgNode]
        val firstReads = mutable.LinkedHashSet.empty[Identifier]

        // Follow each path up to its first read or the assignment that kills the incoming capture.
        while (pending.nonEmpty) {
          val node = pending.removeHead()
          if (visited.add(node) && !overwrites.contains(node)) {
            node match {
              case read: Identifier if readNodes.contains(read) => firstReads ++= sameRead(read)
              case _                                            => pending ++= node.cfgNext
            }
          }
        }
        firstReads.toList
      }
    }
  }

  private def sourcePosition(identifier: Identifier): (Option[Int], Option[Int]) =
    (identifier.lineNumber, identifier.columnNumber)

}
