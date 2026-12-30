package io.joern.dataflowengineoss.passes.reachingdef

import io.shiftleft.codepropertygraph.generated.nodes.*
import io.shiftleft.semanticcpg.language.*

/** The methods of a Java string builder that change it also return it. So in `sb.append("x").append(y)`, the second
  * call changes `sb`, although its receiver is the call `sb.append("x")`.
  */
private[reachingdef] object StringBuilderChains {

  private val BuilderTypes = Set("java.lang.StringBuilder", "java.lang.StringBuffer")

  private val MethodsReturningTheBuilder =
    Set("append", "appendCodePoint", "delete", "deleteCharAt", "insert", "replace", "reverse")

  /** For the builder at the start of a chain, the calls in the chain that stand for the builder and that a later call
    * of the chain changes: `sb.append("x")` for the `sb` in `sb.append("x").append(y)`.
    */
  def changedReceivers(builder: CfgNode): List[Call] = builder match {
    case expression: Expression if isBuilder(expression) =>
      val calls = List.unfold[Call, Expression](expression)(receiver =>
        callReturningTheBuilder(receiver).map(call => (call, call))
      )
      calls.dropRight(1)
    case _ => Nil
  }

  private def isBuilder(expression: Expression): Boolean = expression match {
    case identifier: Identifier => BuilderTypes.contains(identifier.typeFullName)
    case call: Call             => BuilderTypes.contains(call.typeFullName) && call.name.startsWith("<operator>")
    case _                      => false
  }

  private def callReturningTheBuilder(receiver: Expression): Option[Call] =
    Option.when(receiver.argumentIndex == 0)(receiver.astParent).collect {
      case call: Call if MethodsReturningTheBuilder.contains(call.name) => call
    }
}
