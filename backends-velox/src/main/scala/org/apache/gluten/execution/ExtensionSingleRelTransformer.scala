/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.gluten.execution

import org.apache.gluten.metrics.{ExtensionSingleRelMetricsUpdater, MetricsUpdater}
import org.apache.gluten.substrait.SubstraitContext
import org.apache.gluten.substrait.rel.{RelBuilder, RelNode}

import org.apache.spark.sql.catalyst.expressions.{Attribute, AttributeSet, Expression, SortOrder}
import org.apache.spark.sql.catalyst.plans.ReferenceAllColumns
import org.apache.spark.sql.catalyst.plans.physical.{Partitioning, UnknownPartitioning}
import org.apache.spark.sql.execution.{ExplainUtils, SparkPlan}
import org.apache.spark.sql.execution.metric.{SQLMetric, SQLMetrics}

import scala.collection.JavaConverters._

/**
 * Runs a single-input operator that a native library registered in gluten::ExtensionRelRegistry
 * under [[typeUrl]]. It is emitted as a Substrait ExtensionSingleRel carrying [[payload]], which
 * only the registered handler interprets. Validation asks that handler, so a type URL that no
 * loaded library registered fails validation and the original plan is kept.
 *
 * Gluten does not create this node itself: a component's offload rule replaces its own physical
 * node with it.
 *
 * @param typeUrl
 *   the key the native handler is registered under
 * @param payload
 *   operator parameters, opaque to Gluten
 * @param requiredOrdering
 *   the ordering the operator needs within each input partition
 * @param output
 *   the operator's output, which may hold attributes it produces
 */
case class ExtensionSingleRelTransformer(
    typeUrl: String,
    payload: Array[Byte],
    requiredOrdering: Seq[SortOrder],
    output: Seq[Attribute],
    child: SparkPlan)
  extends UnaryTransformSupport
  with ReferenceAllColumns[SparkPlan] {

  override def equals(other: Any): Boolean = other match {
    case o: ExtensionSingleRelTransformer =>
      typeUrl == o.typeUrl && java.util.Arrays.equals(payload, o.payload) &&
      requiredOrdering == o.requiredOrdering && output == o.output && child == o.child
    case _ => false
  }

  override def hashCode(): Int =
    (typeUrl, java.util.Arrays.hashCode(payload), requiredOrdering, output, child).hashCode()

  @transient override lazy val metrics: Map[String, SQLMetric] = Map(
    "numInputRows" -> SQLMetrics.createMetric(sparkContext, "number of input rows"),
    "numOutputRows" -> SQLMetrics.createMetric(sparkContext, "number of output rows"),
    "outputVectors" -> SQLMetrics.createMetric(sparkContext, "number of output vectors"),
    "outputBytes" -> SQLMetrics.createSizeMetric(sparkContext, "number of output bytes"),
    "wallNanos" -> SQLMetrics.createNanoTimingMetric(sparkContext, s"time of $typeUrl"),
    "cpuCount" -> SQLMetrics.createMetric(sparkContext, "cpu wall time count"),
    "peakMemoryBytes" -> SQLMetrics.createSizeMetric(sparkContext, "peak memory bytes"),
    "numMemoryAllocations" -> SQLMetrics.createMetric(sparkContext, "number of memory allocations"),
    "spilledBytes" -> SQLMetrics.createSizeMetric(sparkContext, "bytes written for spilling")
  )

  // The operator is a single Velox operator, so it needs its own updater: without one, Gluten's
  // metrics walk skips this node and attributes every operator below it to the wrong plan node.
  override def metricsUpdater(): MetricsUpdater = new ExtensionSingleRelMetricsUpdater(metrics)

  override def producedAttributes: AttributeSet = outputSet

  override def requiredChildOrdering: Seq[Seq[SortOrder]] = requiredOrdering :: Nil

  // Keep the child's partitioning only while it is expressed in output columns.
  override def outputPartitioning: Partitioning = child.outputPartitioning match {
    case p: Expression if p.references.subsetOf(outputSet) => p
    case p => UnknownPartitioning(p.numPartitions)
  }

  private def getRelNode(
      context: SubstraitContext,
      operatorId: Long,
      input: RelNode,
      validation: Boolean): RelNode = {
    val extensionNode =
      if (validation) RelBuilder.createExtensionNode(child.output.asJava) else null
    RelBuilder.makeExtensionSingleRel(input, typeUrl, payload, extensionNode, context, operatorId)
  }

  override protected def doValidateInternal(): ValidationResult = {
    val context = new SubstraitContext
    val operatorId = context.nextOperatorId(this.nodeName)
    doNativeValidation(context, getRelNode(context, operatorId, null, validation = true))
  }

  override protected def doTransform(context: SubstraitContext): TransformContext = {
    val childCtx = child.asInstanceOf[TransformSupport].transform(context)
    val operatorId = context.nextOperatorId(this.nodeName)
    TransformContext(output, getRelNode(context, operatorId, childCtx.root, validation = false))
  }

  override def verboseStringWithOperatorId(): String =
    s"""
       |$formattedNodeName
       |${ExplainUtils.generateFieldString("Operator", s"$typeUrl, payload=${payload.length}B")}
       |${ExplainUtils.generateFieldString("Ordering", requiredOrdering)}
       |${ExplainUtils.generateFieldString("Input", child.output)}
       |${ExplainUtils.generateFieldString("Output", output)}
       |""".stripMargin

  override def simpleString(maxFields: Int): String =
    s"$nodeName $typeUrl, payload=${payload.length}B"

  override protected def withNewChildInternal(newChild: SparkPlan): ExtensionSingleRelTransformer =
    copy(child = newChild)
}
