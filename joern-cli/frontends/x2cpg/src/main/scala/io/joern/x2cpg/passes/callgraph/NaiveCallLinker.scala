package io.joern.x2cpg.passes.callgraph

import io.shiftleft.codepropertygraph.generated.Cpg
import io.shiftleft.codepropertygraph.generated.nodes.Identifier
import io.shiftleft.codepropertygraph.generated.{EdgeTypes, Languages, PropertyNames}
import io.shiftleft.passes.CpgPass
import io.shiftleft.semanticcpg.language.*

/** Link remaining unlinked calls to methods only by their name (not full name)
  * @param cpg
  *   the target code property graph.
  * @param allowUnverifiedReceivers
  *   whether to consider qualified calls and external methods during name-only linking.
  */
class NaiveCallLinker private[x2cpg] (cpg: Cpg, allowUnverifiedReceivers: Boolean) extends CpgPass(cpg) {

  // Python's type recovery checks receiver bindings. Name-only linking must not reintroduce a shadowed import.
  def this(cpg: Cpg) = this(cpg, allowUnverifiedReceivers = !cpg.metaData.language.contains(Languages.PYTHONSRC))

  override def run(dstGraph: DiffGraphBuilder): Unit = {
    val methodNameToNode = cpg.method.toList.groupBy(_.name)
    val calls            = cpg.call.filter { call =>
      call.outE(EdgeTypes.CALL).isEmpty && (allowUnverifiedReceivers || call.receiver.forall {
        case identifier: Identifier => identifier.name == call.name
        case _                      => false
      })
    }
    for {
      call    <- calls
      methods <- methodNameToNode.get(call.name)
      method  <- methods if allowUnverifiedReceivers || !method.isExternal
    } {
      dstGraph.addEdge(call, method, EdgeTypes.CALL)
      // If we can only find one name with the exact match then we can semi-confidently set it as the full name
      if (methods.sizeIs == 1)
        dstGraph.setNodeProperty(call, PropertyNames.MethodFullName, method.fullName)
    }
  }

}
