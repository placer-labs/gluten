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

#pragma once

#include <functional>
#include <optional>
#include <string>
#include <vector>

#include "velox/core/PlanNode.h"
#include "velox/type/Type.h"

namespace gluten {

/// Handler for a Substrait ExtensionSingleRel, keyed by the type_url of its `detail` Any.
/// Libraries loaded through `udfLibraryPaths` register handlers from their `registerUdf()`.
/// Only std and Velox types cross this boundary, so a handler does not depend on the
/// protobuf or Substrait classes linked into libvelox.so.
struct ExtensionSingleRelHandler {
  /// Returns std::nullopt if the relation can be offloaded, otherwise the reason it cannot.
  /// `payload` is the `detail.value` bytes; `inputType` is the child's output type.
  std::function<std::optional<std::string>(const std::string& payload, const facebook::velox::RowTypePtr& inputType)>
      validate;

  /// Builds the Velox plan node for the relation on top of `child`, using `nodeId` as its id.
  std::function<facebook::velox::core::PlanNodePtr(
      const std::string& payload,
      const facebook::velox::core::PlanNodePtr& child,
      const facebook::velox::core::PlanNodeId& nodeId)>
      convert;
};

class ExtensionRelRegistry {
 public:
  /// Registers `handler` for `typeUrl`. Returns false and keeps the existing handler if
  /// `typeUrl` is already registered. Thread-safe.
  static bool registerSingleRel(const std::string& typeUrl, ExtensionSingleRelHandler handler);

  /// Returns the handler registered for `typeUrl`, or nullptr. Handlers are never removed,
  /// so the pointer stays valid for the life of the process. Thread-safe.
  static const ExtensionSingleRelHandler* findSingleRel(const std::string& typeUrl);

  static std::vector<std::string> registeredSingleRels();
};

} // namespace gluten
