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

#include "substrait/ExtensionRelRegistry.h"

#include <map>
#include <memory>
#include <shared_mutex>

namespace gluten {
namespace {

struct Registry {
  std::shared_mutex mutex;
  // unique_ptr keeps handler addresses stable across inserts.
  std::map<std::string, std::unique_ptr<ExtensionSingleRelHandler>> singleRels;
};

Registry& registry() {
  static Registry instance;
  return instance;
}

} // namespace

bool ExtensionRelRegistry::registerSingleRel(const std::string& typeUrl, ExtensionSingleRelHandler handler) {
  auto& r = registry();
  std::unique_lock lock(r.mutex);
  return r.singleRels.emplace(typeUrl, std::make_unique<ExtensionSingleRelHandler>(std::move(handler))).second;
}

const ExtensionSingleRelHandler* ExtensionRelRegistry::findSingleRel(const std::string& typeUrl) {
  auto& r = registry();
  std::shared_lock lock(r.mutex);
  auto it = r.singleRels.find(typeUrl);
  return it == r.singleRels.end() ? nullptr : it->second.get();
}

std::vector<std::string> ExtensionRelRegistry::registeredSingleRels() {
  auto& r = registry();
  std::shared_lock lock(r.mutex);
  std::vector<std::string> names;
  names.reserve(r.singleRels.size());
  for (const auto& [name, _] : r.singleRels) {
    names.push_back(name);
  }
  return names;
}

} // namespace gluten
