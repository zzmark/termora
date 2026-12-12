/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

/*
 * Termora 基于 Apache MINA SSHD 2.20.1 的最小扩展补丁（见 AGENTS.md），所有修改点均以
 * `// Termora patch START` / `// Termora patch END` 标出，除下列条目外与上游源码完全一致：
 * 1. 新增 List / Objects / CopyOnWriteArrayList 导入
 * 2. 新增 REGISTERED_PARSERS 外部解析器注册表
 * 3. 将原 DEFAULT 拆为 BUILTIN，重构 DEFAULT 优先查内置再查外部解析器，并新增 registerParser
 */

package org.apache.sshd.common.util.buffer.keys;

import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.util.Arrays;
import java.util.Collection;
// Termora patch START: 新增外部解析器注册表所需的集合与并发工具导入
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
// Termora patch END

import org.apache.sshd.common.util.GenericUtils;
import org.apache.sshd.common.util.buffer.Buffer;

/**
 * Parses a raw {@link PublicKey} from a {@link Buffer}
 *
 * @param  <PUB> Type of {@link PublicKey} being extracted
 * @author       <a href="mailto:dev@mina.apache.org">Apache MINA SSHD Project</a>
 */
public interface BufferPublicKeyParser<PUB extends PublicKey> {

    // Termora patch START: 维护外部注册的公钥解析器列表，供 DEFAULT 在内置解析器之后查询
    List<BufferPublicKeyParser<? extends PublicKey>> REGISTERED_PARSERS = new CopyOnWriteArrayList<>();
    // Termora patch END

    BufferPublicKeyParser<PublicKey> EMPTY = new BufferPublicKeyParser<PublicKey>() {
        @Override
        public boolean isKeyTypeSupported(String keyType) {
            return false;
        }

        @Override
        public PublicKey getRawPublicKey(String keyType, Buffer buffer) throws GeneralSecurityException {
            throw new NoSuchAlgorithmException(keyType);
        }

        @Override
        public String toString() {
            return "EMPTY";
        }
    };

    // Termora patch START: 原实现直接命名为 DEFAULT；拆为 BUILTIN 并在 DEFAULT 中先查内置再查 REGISTERED_PARSERS，补充 registerParser
    BufferPublicKeyParser<PublicKey> BUILTIN = aggregate(
            Arrays.asList(
                    RSABufferPublicKeyParser.INSTANCE,
                    DSSBufferPublicKeyParser.INSTANCE,
                    ECBufferPublicKeyParser.INSTANCE,
                    SkECBufferPublicKeyParser.INSTANCE,
                    ED25519BufferPublicKeyParser.INSTANCE,
                    OpenSSHCertPublicKeyParser.INSTANCE,
                    SkED25519BufferPublicKeyParser.INSTANCE));

    BufferPublicKeyParser<PublicKey> DEFAULT = new BufferPublicKeyParser<PublicKey>() {
        @Override
        public boolean isKeyTypeSupported(String keyType) {
            if (BUILTIN.isKeyTypeSupported(keyType)) {
                return true;
            }
            for (BufferPublicKeyParser<? extends PublicKey> p : REGISTERED_PARSERS) {
                if (p.isKeyTypeSupported(keyType)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public PublicKey getRawPublicKey(String keyType, Buffer buffer) throws GeneralSecurityException {
            if (BUILTIN.isKeyTypeSupported(keyType)) {
                return BUILTIN.getRawPublicKey(keyType, buffer);
            }
            for (BufferPublicKeyParser<? extends PublicKey> p : REGISTERED_PARSERS) {
                if (p.isKeyTypeSupported(keyType)) {
                    return p.getRawPublicKey(keyType, buffer);
                }
            }
            throw new NoSuchAlgorithmException("No aggregate matcher for " + keyType);
        }

        @Override
        public String toString() {
            return BUILTIN + "+" + REGISTERED_PARSERS;
        }
    };

    static void registerParser(BufferPublicKeyParser<? extends PublicKey> parser) {
        Objects.requireNonNull(parser, "No parser specified");
        if (!REGISTERED_PARSERS.contains(parser)) {
            REGISTERED_PARSERS.add(parser);
        }
    }
    // Termora patch END

    /**
     * @param  keyType The key type - e.g., "ssh-rsa", "ssh-dss", etc
     * @return         {@code true} if this key type is supported by the parser
     */
    boolean isKeyTypeSupported(String keyType);

    /**
     * @param  keyType                  The key type - e.g., "ssh-rsa", "ssh-dss", etc
     * @param  buffer                   The {@link Buffer} containing the encoded raw public key
     * @return                          The decoded {@link PublicKey}
     * @throws GeneralSecurityException If failed to generate the key
     */
    PUB getRawPublicKey(String keyType, Buffer buffer) throws GeneralSecurityException;

    static BufferPublicKeyParser<PublicKey> aggregate(
            Collection<? extends BufferPublicKeyParser<? extends PublicKey>> parsers) {
        if (GenericUtils.isEmpty(parsers)) {
            return EMPTY;
        }

        return new BufferPublicKeyParser<PublicKey>() {
            @Override
            public boolean isKeyTypeSupported(String keyType) {
                for (BufferPublicKeyParser<? extends PublicKey> p : parsers) {
                    if (p.isKeyTypeSupported(keyType)) {
                        return true;
                    }
                }

                return false;
            }

            @Override
            public PublicKey getRawPublicKey(String keyType, Buffer buffer) throws GeneralSecurityException {
                for (BufferPublicKeyParser<? extends PublicKey> p : parsers) {
                    if (p.isKeyTypeSupported(keyType)) {
                        return p.getRawPublicKey(keyType, buffer);
                    }
                }

                throw new NoSuchAlgorithmException("No aggregate matcher for " + keyType);
            }

            @Override
            public String toString() {
                return String.valueOf(parsers);
            }
        };
    }
}
