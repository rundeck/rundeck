/*
 * Copyright 2016 SimplifyOps, Inc. (http://simplifyops.com)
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

package org.rundeck.plugin.scm.git

import spock.lang.Specification

/**
 * Created by greg on 10/5/15.
 */
class RenameTrackerSpec extends Specification {
    def "trackItem"() {
        given:
        def t = new RenameTracker<String>()

        when:
        t.trackItem("a", "b")

        then:
        t.wasRenamed("a")
        t.renamedValue("a") == "b"
        t.originalValue("b") == "a"
    }
    def "trackItem with revert"() {
        given:
        def t = new RenameTracker<String>()

        when:
        t.trackItem("a", "b")
        t.trackItem("b", "a")

        then:
        !t.wasRenamed("a")
        t.renamedValue("a") == null
        t.originalValue("b") == null
    }

    def "trackItem invalid"() {
        given:
        def t = new RenameTracker<String>()

        when:
        t.trackItem("a", "a")

        then:
        !t.renamedTrackedItems['a']
    }

    def "trackItem rename chain collapses to single entry"() {
        given:
        def t = new RenameTracker<String>()

        when:
        t.trackItem("a", "b")
        t.trackItem("b", "c")

        then:
        t.renamedTrackedItems.size() == 1
        t.renamedValue("a") == "c"
        t.originalValue("c") == "a"
        !t.wasRenamed("b")
    }

    def "trackItem rename chain fully reverted leaves no entries"() {
        given:
        def t = new RenameTracker<String>()

        when:
        t.trackItem("a", "b")
        t.trackItem("b", "c")
        t.trackItem("c", "a")

        then:
        t.renamedTrackedItems.isEmpty()
        !t.wasRenamed("a")
        t.originalValue("a") == null
    }

    def "originalValue and untrack never scan every rename record"() {
        given: "entrySet() is only reached by a scan of the rename map"
        def t = new RenameTracker<String>()
        int[] entrySetCalls = [0]
        def sync = Collections.synchronizedMap(new LinkedHashMap<String, String>() {
            @Override
            Set<Map.Entry<String, String>> entrySet() {
                entrySetCalls[0]++
                super.entrySet()
            }
        })
        t.renamedTrackedItems = sync
        int count = 500
        (1..count).each { t.trackItem("old${it}".toString(), "new${it}".toString()) }

        when:
        def lookups = (1..count).collect { t.originalValue("new${it}".toString()) }
        (1..count).each { t.untrack("new${it}".toString()) }

        then:
        lookups == (1..count).collect { "old${it}".toString() }
        t.renamedTrackedItems.isEmpty()
        t.originalValue('new1') == null
        entrySetCalls[0] == 0
    }

    def "a rename chain collapses and untracking either end clears the record and its inverse"() {
        given:
        def t = new RenameTracker<String>()
        t.trackItem('a', 'b')
        t.trackItem('b', 'c')

        expect: "a->b, b->c collapses to a->c"
        t.renamedValue('a') == 'c'
        t.originalValue('c') == 'a'
        t.originalValue('b') == null

        when:
        t.untrack('c')

        then:
        t.renamedTrackedItems.isEmpty()
        t.originalValue('c') == null
    }
}
