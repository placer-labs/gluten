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

#include <folly/init/Init.h>

#include "FilePathGenerator.h"
#include "JsonToProtoConverter.h"

#include "substrait/ExtensionRelRegistry.h"
#include "substrait/SubstraitToVeloxPlan.h"
#include "substrait/SubstraitToVeloxPlanValidator.h"
#include "velox/common/base/tests/GTestUtils.h"
#include "velox/exec/Operator.h"
#include "velox/exec/tests/utils/OperatorTestBase.h"

using namespace facebook::velox;
using namespace facebook::velox::exec;
using namespace facebook::velox::exec::test;

namespace gluten {
namespace {

constexpr const char* kRepeatTypeUrl = "gluten.test/repeat_rows";

// Toy operator modeled on velox/examples/OperatorExtensibility.cpp: emits every input row
// `times` times, with `times` taken from the ExtensionSingleRel payload.
class RepeatRowsNode : public core::PlanNode {
 public:
  RepeatRowsNode(const core::PlanNodeId& id, int32_t times, core::PlanNodePtr source)
      : PlanNode(id), times_(times), sources_{std::move(source)} {}

  const RowTypePtr& outputType() const override {
    return sources_.front()->outputType();
  }

  const std::vector<core::PlanNodePtr>& sources() const override {
    return sources_;
  }

  std::string_view name() const override {
    return "RepeatRows";
  }

  int32_t times() const {
    return times_;
  }

 private:
  void addDetails(std::stringstream& stream) const override {
    stream << "times: " << times_;
  }

  const int32_t times_;
  const std::vector<core::PlanNodePtr> sources_;
};

class RepeatRowsOperator : public Operator {
 public:
  RepeatRowsOperator(int32_t operatorId, DriverCtx* driverCtx, const std::shared_ptr<const RepeatRowsNode>& node)
      : Operator(driverCtx, node->outputType(), operatorId, node->id(), "RepeatRows"), times_(node->times()) {}

  bool needsInput() const override {
    return !noMoreInput_ && input_ == nullptr;
  }

  void addInput(RowVectorPtr input) override {
    input_ = std::move(input);
  }

  RowVectorPtr getOutput() override {
    if (input_ == nullptr) {
      return nullptr;
    }
    auto input = std::move(input_);
    const vector_size_t outputSize = input->size() * times_;
    BufferPtr indices = allocateIndices(outputSize, pool());
    auto* rawIndices = indices->asMutable<vector_size_t>();
    for (vector_size_t i = 0; i < outputSize; ++i) {
      rawIndices[i] = i / times_;
    }
    std::vector<VectorPtr> children;
    children.reserve(input->childrenSize());
    for (const auto& child : input->children()) {
      children.push_back(BaseVector::wrapInDictionary(nullptr, indices, outputSize, child));
    }
    return std::make_shared<RowVector>(pool(), input->type(), nullptr, outputSize, std::move(children));
  }

  BlockingReason isBlocked(ContinueFuture* /*future*/) override {
    return BlockingReason::kNotBlocked;
  }

  bool isFinished() override {
    return noMoreInput_ && input_ == nullptr;
  }

 private:
  const int32_t times_;
};

class RepeatRowsTranslator : public Operator::PlanNodeTranslator {
 public:
  std::unique_ptr<Operator> toOperator(DriverCtx* ctx, int32_t id, const core::PlanNodePtr& node) override {
    if (auto repeat = std::dynamic_pointer_cast<const RepeatRowsNode>(node)) {
      return std::make_unique<RepeatRowsOperator>(id, ctx, repeat);
    }
    return nullptr;
  }
};

std::optional<int32_t> parseTimes(const std::string& payload) {
  try {
    size_t pos = 0;
    const int times = std::stoi(payload, &pos);
    if (pos != payload.size() || times <= 0) {
      return std::nullopt;
    }
    return times;
  } catch (const std::exception&) {
    return std::nullopt;
  }
}

void registerRepeatRows() {
  static const bool registered = [] {
    Operator::registerOperator(std::make_unique<RepeatRowsTranslator>());
    return ExtensionRelRegistry::registerSingleRel(
        kRepeatTypeUrl,
        ExtensionSingleRelHandler{
            .validate = [](const std::string& payload, const RowTypePtr& inputType) -> std::optional<std::string> {
              if (!parseTimes(payload).has_value()) {
                return "payload must be a positive integer, got '" + payload + "'";
              }
              if (inputType->size() == 0) {
                return std::string("input must have at least one column");
              }
              return std::nullopt;
            },
            .convert = [](const std::string& payload, const core::PlanNodePtr& child, const core::PlanNodeId& nodeId)
                -> core::PlanNodePtr {
              auto times = parseTimes(payload);
              VELOX_USER_CHECK(times.has_value(), "Invalid repeat_rows payload '{}'", payload);
              return std::make_shared<RepeatRowsNode>(nodeId, *times, child);
            }});
  }();
  ASSERT_TRUE(registered);
}

::substrait::Rel makeExtensionRel(const std::string& typeUrl, const std::string& payload) {
  ::substrait::Rel rel;
  auto* detail = rel.mutable_extension_single()->mutable_detail();
  detail->set_type_url(typeUrl);
  detail->set_value(payload);
  return rel;
}

// Wraps the root input of a plan in an ExtensionSingleRel.
void wrapRoot(::substrait::Plan& plan, const std::string& typeUrl, const std::string& payload) {
  auto* root = plan.mutable_relations(0)->mutable_root();
  auto ext = makeExtensionRel(typeUrl, payload);
  ext.mutable_extension_single()->mutable_input()->Swap(root->mutable_input());
  root->mutable_input()->Swap(&ext);
}

// An ExtensionSingleRel as Gluten validates it: no input, input types in common.advanced_extension.
::substrait::Plan makeValidationPlan(const std::string& typeUrl, const std::string& payload, bool withInputTypes) {
  ::substrait::Plan plan;
  auto rel = makeExtensionRel(typeUrl, payload);
  if (withInputTypes) {
    ::substrait::Type inputType;
    auto* fields = inputType.mutable_struct_();
    fields->add_types()->mutable_i64()->set_nullability(::substrait::Type_Nullability_NULLABILITY_NULLABLE);
    fields->add_types()->mutable_string()->set_nullability(::substrait::Type_Nullability_NULLABILITY_NULLABLE);
    rel.mutable_extension_single()->mutable_common()->mutable_advanced_extension()->mutable_enhancement()->PackFrom(
        inputType);
  }
  plan.add_relations()->mutable_root()->mutable_input()->Swap(&rel);
  return plan;
}

} // namespace

class ExtensionRelRegistryTest : public OperatorTestBase {
 protected:
  void SetUp() override {
    OperatorTestBase::SetUp();
    registerRepeatRows();
  }

  core::PlanNodePtr toVeloxPlan(const ::substrait::Plan& plan) {
    auto veloxCfg =
        std::make_shared<facebook::velox::config::ConfigBase>(std::unordered_map<std::string, std::string>());
    auto converter = std::make_shared<SubstraitToVeloxPlanConverter>(
        pool_.get(),
        veloxCfg.get(),
        std::vector<std::shared_ptr<ResultIterator>>{},
        VeloxConnectorIds{},
        std::nullopt,
        std::nullopt,
        true);
    return converter->toVeloxPlan(plan);
  }

  bool validate(const ::substrait::Plan& plan) {
    return std::make_shared<SubstraitToVeloxPlanValidator>(pool_.get())->validate(plan);
  }

  ::substrait::Plan virtualTablePlan() {
    ::substrait::Plan plan;
    JsonToProtoConverter::readFromFile(FilePathGenerator::getDataFilePath("substrait_virtualTable.json"), plan);
    return plan;
  }

  // Rows of substrait_virtualTable.json.
  RowVectorPtr virtualTableData() {
    return makeRowVector(
        {makeFlatVector<int64_t>({2499109626526694126, 2342493223442167775, 4077358421272316858}),
         makeFlatVector<int32_t>({581869302, -708632711, -133711905}),
         makeFlatVector<double>({0.90579193414549275, 0.96886777112423139, 0.63235925003444637}),
         makeFlatVector<bool>({true, false, false}),
         makeFlatVector<int32_t>(3, nullptr, nullEvery(1))});
  }
};

TEST_F(ExtensionRelRegistryTest, registerAndFind) {
  ASSERT_NE(ExtensionRelRegistry::findSingleRel(kRepeatTypeUrl), nullptr);
  ASSERT_EQ(ExtensionRelRegistry::findSingleRel("gluten.test/unknown"), nullptr);
  ASSERT_FALSE(ExtensionRelRegistry::registerSingleRel(kRepeatTypeUrl, ExtensionSingleRelHandler{}));
  auto names = ExtensionRelRegistry::registeredSingleRels();
  ASSERT_NE(std::find(names.begin(), names.end(), kRepeatTypeUrl), names.end());
}

TEST_F(ExtensionRelRegistryTest, convertAndExecute) {
  auto plan = virtualTablePlan();
  wrapRoot(plan, kRepeatTypeUrl, "3");
  auto veloxPlan = toVeloxPlan(plan);

  auto repeat = std::dynamic_pointer_cast<const RepeatRowsNode>(veloxPlan);
  ASSERT_NE(repeat, nullptr) << veloxPlan->toString(true, true);
  ASSERT_EQ(repeat->times(), 3);
  ASSERT_EQ(repeat->sources().size(), 1);
  ASSERT_EQ(repeat->sources()[0]->name(), "Values");

  createDuckDbTable({virtualTableData()});
  assertQuery(veloxPlan, "SELECT tmp.* FROM tmp, range(3)");
}

TEST_F(ExtensionRelRegistryTest, convertUnknownTypeUrl) {
  auto plan = virtualTablePlan();
  wrapRoot(plan, "gluten.test/unknown", "3");
  VELOX_ASSERT_THROW(toVeloxPlan(plan), "No ExtensionSingleRel handler registered for 'gluten.test/unknown'");
}

TEST_F(ExtensionRelRegistryTest, convertRejectsBadPayload) {
  auto plan = virtualTablePlan();
  wrapRoot(plan, kRepeatTypeUrl, "zero");
  VELOX_ASSERT_THROW(toVeloxPlan(plan), "Invalid repeat_rows payload 'zero'");
}

TEST_F(ExtensionRelRegistryTest, validate) {
  ASSERT_TRUE(validate(makeValidationPlan(kRepeatTypeUrl, "2", true)));
  ASSERT_FALSE(validate(makeValidationPlan(kRepeatTypeUrl, "0", true)));
  ASSERT_FALSE(validate(makeValidationPlan(kRepeatTypeUrl, "2", false)));
  ASSERT_FALSE(validate(makeValidationPlan("gluten.test/unknown", "2", true)));
}

TEST_F(ExtensionRelRegistryTest, validateWithInput) {
  auto plan = virtualTablePlan();
  wrapRoot(plan, kRepeatTypeUrl, "2");
  ::substrait::Type inputType;
  auto* fields = inputType.mutable_struct_();
  for (int i = 0; i < 5; ++i) {
    fields->add_types()->mutable_i64()->set_nullability(::substrait::Type_Nullability_NULLABILITY_NULLABLE);
  }
  plan.mutable_relations(0)
      ->mutable_root()
      ->mutable_input()
      ->mutable_extension_single()
      ->mutable_common()
      ->mutable_advanced_extension()
      ->mutable_enhancement()
      ->PackFrom(inputType);
  ASSERT_TRUE(validate(plan));
}

} // namespace gluten

int main(int argc, char** argv) {
  testing::InitGoogleTest(&argc, argv);
  folly::init(&argc, &argv, false);
  return RUN_ALL_TESTS();
}
