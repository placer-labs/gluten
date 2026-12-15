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

import org.apache.gluten.substrait.SubstraitContext
import org.apache.gluten.substrait.rel.RelBuilder

import org.apache.spark.SparkConf

import scala.collection.JavaConverters._

class ExtensionSingleRelTransformerSuite extends VeloxWholeStageTransformerSuite {
  override protected val resourcePath: String = "/tpch-data-parquet"
  override protected val fileFormat: String = "parquet"

  override protected def sparkConf: SparkConf =
    super.sparkConf
      .set("spark.memory.offHeap.size", "2g")
      .set("spark.sql.ansi.enabled", "false")

  override def beforeAll(): Unit = {
    super.beforeAll()
    spark.range(10).selectExpr("id", "cast(id as string) as s").write.saveAsTable("ext_t")
  }

  override def afterAll(): Unit = {
    spark.sql("DROP TABLE IF EXISTS ext_t")
    super.afterAll()
  }

  private def scanTransformer(): TransformSupport =
    spark
      .table("ext_t")
      .queryExecution
      .executedPlan
      .collectFirst { case t: TransformSupport => t }
      .get

  test("ExtensionSingleRel carries the type URL and payload") {
    val child = scanTransformer()
    val payload = Array[Byte](1, 2, 3)
    val context = new SubstraitContext
    val withTypes = RelBuilder
      .makeExtensionSingleRel(
        null,
        "test/op",
        payload,
        RelBuilder.createExtensionNode(child.output.asJava),
        context,
        context.nextOperatorId("test"))
      .toProtobuf
    assert(withTypes.hasExtensionSingle)
    val rel = withTypes.getExtensionSingle
    assert(rel.getDetail.getTypeUrl == "test/op")
    assert(rel.getDetail.getValue.toByteArray.sameElements(payload))
    assert(rel.getCommon.hasAdvancedExtension)

    val withoutTypes = RelBuilder
      .makeExtensionSingleRel(null, "test/op", payload, null, context, context.nextOperatorId("t"))
      .toProtobuf
    assert(!withoutTypes.getExtensionSingle.getCommon.hasAdvancedExtension)
  }

  test("a type URL without a registered handler fails native validation") {
    val child = scanTransformer()
    val transformer = ExtensionSingleRelTransformer(
      "test/unregistered",
      Array[Byte](1, 2, 3),
      Seq.empty,
      child.output,
      child)
    val result = transformer.doValidate()
    assert(!result.ok())
    assert(
      result.reason().contains("No ExtensionSingleRel handler registered for 'test/unregistered'"),
      result.reason())
  }

  test("equality compares the payload by content") {
    val child = scanTransformer()
    def make(payload: Array[Byte]): ExtensionSingleRelTransformer =
      ExtensionSingleRelTransformer("test/op", payload, Seq.empty, child.output, child)
    assert(make(Array[Byte](1, 2)) == make(Array[Byte](1, 2)))
    assert(make(Array[Byte](1, 2)).hashCode == make(Array[Byte](1, 2)).hashCode)
    assert(make(Array[Byte](1, 2)) != make(Array[Byte](1, 3)))
  }
}
