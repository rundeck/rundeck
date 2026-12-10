/*
 * Copyright 2026 Rundeck, Inc. (http://rundeck.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dtolabs.rundeck.core.http;

import java.io.IOException;
import java.net.InetAddress;

/**
 * Resolves a host name to the addresses a client is allowed to connect to.
 * Implementations reject destinations that are not permitted by throwing
 * {@link DestinationNotAllowedException}. When installed on an {@link HttpClient} the
 * addresses returned here are the ones used to open the connection, so the addresses that were
 * validated are the ones contacted.
 */
public interface DestinationResolver {
    /**
     * @param host DNS name or literal address
     * @return the addresses to connect to, never empty
     * @throws DestinationNotAllowedException when any resolved address is not permitted
     * @throws java.net.UnknownHostException  when the name cannot be resolved
     * @throws IOException                    on other resolution failures
     */
    InetAddress[] resolve(String host) throws IOException;

    /**
     * @return true when this resolver rejects destinations. Clients that cannot apply the resolver
     * to a request (for example because a proxy resolves the target) use this to decide whether to
     * fail closed. The default is true, the conservative answer for an unknown implementation.
     */
    default boolean isBlockingEnabled() {
        return true;
    }
}
