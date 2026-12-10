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

/**
 * Thrown when an outbound request destination is rejected by policy, for example
 * because the host resolves to a loopback, link-local or private network address.
 * The message never contains the resolved address; that detail is only logged.
 */
public class DestinationNotAllowedException extends IOException {
    public DestinationNotAllowedException(final String message) {
        super(message);
    }
}
