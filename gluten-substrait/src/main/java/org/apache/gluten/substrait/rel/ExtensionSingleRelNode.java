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
package org.apache.gluten.substrait.rel;

import org.apache.gluten.substrait.extensions.AdvancedExtensionNode;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import io.substrait.proto.ExtensionSingleRel;
import io.substrait.proto.Rel;
import io.substrait.proto.RelCommon;

import java.io.Serializable;
import java.util.Collections;
import java.util.List;

/**
 * A Substrait ExtensionSingleRel whose detail is an opaque payload tagged with a type URL. The
 * Velox backend dispatches it to the handler registered for that type URL in
 * gluten::ExtensionRelRegistry. For validation, the input row type goes to
 * common.advanced_extension, where the native validator reads it.
 */
public class ExtensionSingleRelNode implements RelNode, Serializable {
  private final RelNode input;
  private final String typeUrl;
  private final byte[] payload;
  private final AdvancedExtensionNode extensionNode;

  ExtensionSingleRelNode(
      RelNode input, String typeUrl, byte[] payload, AdvancedExtensionNode extensionNode) {
    this.input = input;
    this.typeUrl = typeUrl;
    this.payload = payload;
    this.extensionNode = extensionNode;
  }

  @Override
  public Rel toProtobuf() {
    RelCommon.Builder relCommonBuilder = RelCommon.newBuilder();
    relCommonBuilder.setDirect(RelCommon.Direct.newBuilder());
    if (extensionNode != null) {
      relCommonBuilder.setAdvancedExtension(extensionNode.toProtobuf());
    }

    ExtensionSingleRel.Builder extensionBuilder = ExtensionSingleRel.newBuilder();
    extensionBuilder.setCommon(relCommonBuilder.build());
    if (input != null) {
      extensionBuilder.setInput(input.toProtobuf());
    }
    extensionBuilder.setDetail(
        Any.newBuilder().setTypeUrl(typeUrl).setValue(ByteString.copyFrom(payload)).build());

    Rel.Builder relBuilder = Rel.newBuilder();
    relBuilder.setExtensionSingle(extensionBuilder.build());
    return relBuilder.build();
  }

  @Override
  public List<RelNode> childNodes() {
    return Collections.singletonList(input);
  }
}
