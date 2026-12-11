%{--
- Copyright 2019 Rundeck, Inc. (https://www.rundeck.com)
-
- Licensed under the Apache License, Version 2.0 (the "License");
- you may not use this file except in compliance with the License.
- You may obtain a copy of the License at
-
- http://www.apache.org/licenses/LICENSE-2.0
-
- Unless required by applicable law or agreed to in writing, software
- distributed under the License is distributed on an "AS IS" BASIS,
- WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
- See the License for the specific language governing permissions and
- limitations under the License.
--}%

<%@ page import="grails.util.Environment" contentType="text/html;charset=UTF-8" %>
<html>

<head>
  <title>
    <g:appTitle /> -
    <g:message code="request.error.notfound.title" />
  </title>
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <link rel="SHORTCUT" href="${g.resource(dir: 'images', file: 'favicon-152.png')}" />
  <link rel="favicon" href="${g.resource(dir: 'images', file: 'favicon-152.png')}" />
  <link rel="shortcut icon" href="${g.resource(dir: 'images', file: g.appFavicon())}"/>
  <link rel="apple-touch-icon-precomposed" href="${g.resource(dir: 'images', file: 'favicon-152.png')}" />
  %{-- Core theme styles from ui-trellis --}%
  <asset:stylesheet href="static/css/components/theme.css"/>

  <g:if test="${Environment.isDevelopmentEnvironmentAvailable()}">
    <asset:javascript src="vendor/vue.global.js"/>
  </g:if>
  <g:else>
    <asset:javascript src="vendor/vue.global.prod.js"/>
  </g:else>
  <asset:javascript src="static/js/chunk-common.js"/>
  <asset:javascript src="static/js/chunk-vendors.js"/>
  <asset:javascript src="static/components/server-identity.js" asset-defer="true" />
  <!--[if lt IE 9]>
    <asset:javascript src="respond.min.js"/>
    <![endif]-->
  <asset:javascript src="vendor/jquery.js" />
  <g:render template="/common/css"/>
  <asset:javascript src="bootstrap-all.js" />
</head>

<g:if test="${!exception && request.getAttribute('jakarta.servlet.error.exception')}">
  <%
    exception=request.getAttribute('jakarta.servlet.error.exception').cause
  %>
</g:if>
<body id="four-oh-four-page">
    <div class="four-oh-four">
      <div style="padding-top:16vh;">
        <div>
          <div class="col-xs-12 col-sm-6 space-cat-container">
            <g:if test="${!grailsApplication.config.getProperty('rundeck.feature.fourOhFour.hideSpaceCat', Boolean, false)}">
              <asset:image src="spacecat/saucer-cat.png" class="img-responsive"
                alt="Space Cat" />
            </g:if>
          </div>
          <div class="col-xs-12 col-sm-6 four-oh-four-messaging">
            <h1>${response.getStatus()}</h1>
            <h3>There was an unexpected error</h3>
            <h4>Please check the service log for more details.</h4>
            <h4>At ${new Date()}</h4>
            <g:if test="${request.getAttribute('jakarta.servlet.error.message')}">
              <h5><g:enc>${request.getAttribute('jakarta.servlet.error.message')}</g:enc></h5>
            </g:if>
            <h5><g:enc>${exception?.message}</g:enc></h5>
            <div>
              <h5>
                %{-- Spring Boot 4 / Jetty 12 reach this page through an ERROR dispatch, not a
                     FORWARD, so jakarta.servlet.forward.request_uri is absent and forwardURI falls
                     back to getRequestURI(), which is "/error". The original path is in the error
                     attribute. --}%
                URI: <g:enc>${request.getAttribute('jakarta.servlet.error.request_uri') ?: request.forwardURI}</g:enc>
              </h5>
            </div>
            <div>
              <g:set var="titleLink" value="${grailsApplication.config.getProperty('rundeck.gui.titleLink', String)}"/>
              <a href="${titleLink ? enc(attr:titleLink) : g.createLink(uri: '/')}"
                class="
                btn btn-lg return-button">Return to Home Page</a>
            </div>
          </div>
        </div>
      </div>
      <g:render template="/common/footer" />
    </div>
<asset:deferredScripts/>
</body>

</html>
