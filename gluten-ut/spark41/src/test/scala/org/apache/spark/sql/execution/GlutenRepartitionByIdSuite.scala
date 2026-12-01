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
package org.apache.spark.sql.execution

import org.apache.gluten.config.GlutenConfig

import org.apache.spark.SparkConf
import org.apache.spark.shuffle.{ColumnarShuffleDependency, GlutenShuffleUtils}
import org.apache.spark.sql.{DataFrame, GlutenSQLTestsTrait, Row}
import org.apache.spark.sql.catalyst.plans.physical.ShufflePartitionIdPassThrough
import org.apache.spark.sql.execution.exchange.ShuffleExchangeExec
import org.apache.spark.sql.functions._
import org.apache.spark.sql.internal.SQLConf

class GlutenRepartitionByIdSuite extends GlutenSQLTestsTrait {
  import testImplicits._

  override def sparkConf: SparkConf = {
    super.sparkConf
      .set("spark.shuffle.manager", "org.apache.spark.shuffle.sort.ColumnarShuffleManager")
      .set(SQLConf.ANSI_ENABLED.key, "false")
  }

  private def withPartitionIds(df: DataFrame): DataFrame =
    df.select(spark_partition_id().as("pid"), col("*"))

  private def vanilla(f: => DataFrame): Seq[Row] =
    withSQLConf(GlutenConfig.GLUTEN_ENABLED.key -> "false") {
      val df = f
      val rows = df.collect().toSeq
      val plan = getExecutedPlan(df)
      assert(plan.exists(_.isInstanceOf[ShuffleExchangeExec]), s"expected vanilla plan:\n$plan")
      rows
    }

  private def assertNativePassThrough(df: DataFrame, numPartitions: Int): Unit = {
    val plan = getExecutedPlan(df)
    val exchanges = plan.collect { case e: ColumnarShuffleExchangeExec => e }
    assert(
      exchanges.exists {
        e =>
          val nativeName = e.columnarShuffleDependency match {
            case d: ColumnarShuffleDependency[_, _, _] => d.nativePartitioning.getShortName
            case _ => ""
          }
          val passThrough = e.outputPartitioning match {
            case p: ShufflePartitionIdPassThrough => p.numPartitions == numPartitions
            case _ => false
          }
          passThrough && nativeName == GlutenShuffleUtils.PartitionIdPassThroughShortName
      },
      s"no native pass-through exchange in plan:\n$plan"
    )
    assert(!plan.exists(_.isInstanceOf[ShuffleExchangeExec]), s"vanilla shuffle in plan:\n$plan")
  }

  private def checkAgainstVanilla(numPartitions: Int)(f: => DataFrame): Seq[Row] = {
    Seq("true", "false").map {
      aqe =>
        withSQLConf(SQLConf.ADAPTIVE_EXECUTION_ENABLED.key -> aqe) {
          val expected = vanilla(withPartitionIds(f))
          val df = withPartitionIds(f)
          checkAnswer(df, expected)
          assertNativePassThrough(df, numPartitions)
          expected
        }
    }.head
  }

  testGluten("in-range partition ids") {
    val n = 7
    val rows = checkAgainstVanilla(n) {
      spark
        .range(0, 1000, 1, 5)
        .select($"id", ($"id" % n).cast("int").as("p"), $"id".cast("string").as("s"))
        .repartitionById(n, $"p")
    }
    assert(rows.forall(r => r.getInt(0) == r.getInt(2)))
    assert(rows.map(_.getInt(0)).toSet == (0 until n).toSet)
  }

  testGluten("negative and out-of-range ids use pmod") {
    val n = 10
    val rows = checkAgainstVanilla(n) {
      spark
        .range(0, 100, 1, 3)
        .select($"id", ($"id" * 3 - 50).cast("int").as("p"))
        .repartitionById(n, $"p")
    }
    assert(rows.forall(r => r.getInt(0) == Math.floorMod(r.getInt(2), n)))
  }

  testGluten("null partition id goes to partition 0") {
    val n = 5
    val rows = checkAgainstVanilla(n) {
      spark
        .range(0, 200, 1, 4)
        .select($"id", when($"id" % 3 === 0, lit(null)).otherwise(($"id" % n).cast("int")).as("p"))
        .repartitionById(n, $"p")
    }
    assert(rows.filter(_.isNullAt(2)).forall(_.getInt(0) == 0))
    assert(rows.exists(_.isNullAt(2)))
  }

  testGluten("nested and string payload columns pass through") {
    val n = 4
    checkAgainstVanilla(n) {
      spark
        .range(0, 300, 1, 3)
        .select(
          ($"id" % n).cast("int").as("p"),
          struct($"id".as("a"), concat(lit("v"), $"id".cast("string")).as("b")).as("st"),
          array($"id", $"id" + 1).as("arr"))
        .repartitionById(n, $"p")
    }
  }

  testGluten("AQE coalescing keeps the requested partition count") {
    val n = 50
    withSQLConf(
      SQLConf.ADAPTIVE_EXECUTION_ENABLED.key -> "true",
      SQLConf.COALESCE_PARTITIONS_ENABLED.key -> "true",
      SQLConf.ADVISORY_PARTITION_SIZE_IN_BYTES.key -> "1MB"
    ) {
      def q: DataFrame =
        spark
          .range(0, 2000, 1, 4)
          .select($"id", ($"id" % n).cast("int").as("p"))
          .repartitionById(n, $"p")
      val expected = vanilla(withPartitionIds(q))
      val df = withPartitionIds(q)
      checkAnswer(df, expected)
      assertNativePassThrough(df, n)
      assert(q.rdd.getNumPartitions == n)
    }
  }

  testGluten("groupBy on the id column reuses the pass-through shuffle") {
    val n = 10
    def q: DataFrame =
      spark
        .range(0, 500, 1, 3)
        .select(($"id" % n).cast("int").as("p"), $"id")
        .repartitionById(n, $"p")
        .groupBy($"p")
        .agg(sum($"id").as("s"))
    val expected = vanilla(q)
    val df = q
    checkAnswer(df, expected)
    val plan = getExecutedPlan(df)
    assert(plan.collect { case e: ColumnarShuffleExchangeExec => e }.size == 1, plan)
  }
}
