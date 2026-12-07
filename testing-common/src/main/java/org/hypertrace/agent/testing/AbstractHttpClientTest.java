/*
 * Copyright The Hypertrace Authors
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

package org.hypertrace.agent.testing;

import io.opentelemetry.proto.trace.v1.Span;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public abstract class AbstractHttpClientTest extends AbstractInstrumenterTest {

  private static final String ECHO_PATH_FORMAT = "http://localhost:%d/echo";
  private static final String GET_NO_CONTENT_PATH_FORMAT = "http://localhost:%d/get_no_content";
  private static final String GET_JSON_PATH_FORMAT = "http://localhost:%d/get_json";
  private static final String GET_GZIP_FORMAT = "http://localhost:%d/gzip";
  private static final String VERIFY_HEADERS_FORMAT = "http://localhost:%d/verify_headers";
  private static final int DEFAULT_BODY_MAX_SIZE_BYTES = 131072;
  private static final String HEADER_NAME = "headername";
  private static final String HEADER_VALUE = "headerValue";
  private static final Map<String, String> headers;

  protected static final TestHttpServer testHttpServer = new TestHttpServer();

  static {
    Map<String, String> headersMap = new HashMap<>();
    headersMap.put(HEADER_NAME, HEADER_VALUE);
    headers = Collections.unmodifiableMap(headersMap);
  }

  private final boolean hasResponseBodySpan;

  public AbstractHttpClientTest(boolean hasResponseBodySpan) {
    this.hasResponseBodySpan = hasResponseBodySpan;
  }

  /**
   * Whether the instrumentation under test captures multipart/form-data request bodies as base64 of
   * the raw bytes ({@code http.request.body.base64}). Clients that do not yet are only checked for
   * not breaking the request.
   */
  protected boolean capturesMultipartAsBase64() {
    return false;
  }

  @BeforeAll
  public static void startServer() throws Exception {
    testHttpServer.start();
  }

  @AfterAll
  public static void closeServer() throws Exception {
    testHttpServer.close();
  }

  /**
   * Make request using client and return response status code and body
   *
   * @param uri URI to send request to
   * @param headers Request headers
   * @param body Request body
   * @param contentType Content-type of request body
   * @return status code and body of response
   */
  public abstract Response doPostRequest(
      String uri, Map<String, String> headers, String body, String contentType)
      throws IOException, ExecutionException, InterruptedException, TimeoutException;

  /**
   * Make request using client and return response status code and body
   *
   * @param uri URI to send request to
   * @param headers Request headers
   * @return status code and body of response
   */
  public abstract Response doGetRequest(String uri, Map<String, String> headers)
      throws IOException, ExecutionException, InterruptedException, TimeoutException;

  @Test
  public void postJson_echo()
      throws TimeoutException, InterruptedException, IOException, ExecutionException {
    String body = "{\"foo\": \"bar\"}";
    String uri = String.format(ECHO_PATH_FORMAT, testHttpServer.port());

    Response response = doPostRequest(uri, headers, body, "application/json");

    Assertions.assertEquals(200, response.statusCode);
    Assertions.assertEquals(body, response.body);

    TEST_WRITER.waitForTraces(1);
    List<List<Span>> traces;
    if (hasResponseBodySpan) {
      // exclude server spans
      traces =
          TEST_WRITER.waitForSpans(
              2, span -> span.getKind().equals(Span.SpanKind.SPAN_KIND_SERVER));
    } else {
      // exclude server spans
      traces =
          TEST_WRITER.waitForSpans(
              1,
              span ->
                  !span.getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)
                      || span.getAttributesList().stream()
                          .noneMatch(
                              keyValue ->
                                  keyValue.getKey().equals("http.url")
                                      && keyValue.getValue().getStringValue().contains("/echo")));
    }
    Assertions.assertEquals(1, traces.size());
    Span clientSpan = traces.get(0).get(0);

    if (hasResponseBodySpan) {
      Assertions.assertEquals(2, traces.get(0).size());
      Span responseBodySpan = traces.get(0).get(1);
      if (traces.get(0).get(1).getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)) {
        clientSpan = traces.get(0).get(1);
        responseBodySpan = traces.get(0).get(0);
      }
      assertBodies(clientSpan, responseBodySpan, body, body);
      Assertions.assertNotNull(
          TEST_WRITER.getAttributesMap(responseBodySpan).get("http.response.header.content-type"));
    } else {
      Assertions.assertEquals(1, traces.get(0).size());
      assertRequestAndResponseBody(clientSpan, body, body);
    }
  }

  @Test
  public void postUrlEncoded_echo()
      throws TimeoutException, InterruptedException, IOException, ExecutionException {
    String body = "key1=value1&key2=value2";
    String uri = String.format(ECHO_PATH_FORMAT, testHttpServer.port());

    Response response = doPostRequest(uri, headers, body, "application/x-www-form-urlencoded");

    Assertions.assertEquals(200, response.statusCode);
    Assertions.assertEquals(body, response.body);

    TEST_WRITER.waitForTraces(1);
    List<List<Span>> traces;
    if (hasResponseBodySpan) {
      traces =
          TEST_WRITER.waitForSpans(
              2, span -> span.getKind().equals(Span.SpanKind.SPAN_KIND_SERVER));
    } else {
      traces =
          TEST_WRITER.waitForSpans(
              1,
              span ->
                  !span.getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)
                      || span.getAttributesList().stream()
                          .noneMatch(
                              keyValue ->
                                  keyValue.getKey().equals("http.url")
                                      && keyValue.getValue().getStringValue().contains("/echo")));
    }
    Assertions.assertEquals(1, traces.size());
    Span clientSpan = traces.get(0).get(0);

    if (hasResponseBodySpan) {
      Assertions.assertEquals(2, traces.get(0).size());
      Span responseBodySpan = traces.get(0).get(1);
      if (traces.get(0).get(1).getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)) {
        clientSpan = traces.get(0).get(1);
        responseBodySpan = traces.get(0).get(0);
      }
      assertBodies(clientSpan, responseBodySpan, body, body);
    } else {
      Assertions.assertEquals(1, traces.get(0).size());
      assertRequestAndResponseBody(clientSpan, body, body);
    }
  }

  @Test
  public void postPlainText_echo()
      throws TimeoutException, InterruptedException, IOException, ExecutionException {
    String body = "foobar";
    String uri = String.format(ECHO_PATH_FORMAT, testHttpServer.port());

    Response response = doPostRequest(uri, headers, body, "text/plain");

    Assertions.assertEquals(200, response.statusCode);
    Assertions.assertEquals(body, response.body);

    TEST_WRITER.waitForTraces(1);
    List<List<Span>> traces =
        TEST_WRITER.waitForSpans(
            1,
            span ->
                !span.getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)
                    || span.getAttributesList().stream()
                        .noneMatch(
                            keyValue ->
                                keyValue.getKey().equals("http.url")
                                    && keyValue.getValue().getStringValue().contains("/echo")));
    Assertions.assertEquals(1, traces.size());
    Assertions.assertEquals(1, traces.get(0).size());
    Span clientSpan = traces.get(0).get(0);

    assertHeaders(clientSpan);
    assertNoBodies(clientSpan);
  }

  @Test
  public void postMultipartFormData_echo()
      throws TimeoutException, InterruptedException, IOException, ExecutionException {
    assertMultipartEcho(
        "--b\r\nContent-Disposition: form-data; name=\"note\"\r\n\r\nhello\r\n--b--\r\n");
  }

  /** Capturing must never break or alter the application's request, whatever the body is. */
  @Test
  public void postMalformedMultipartFormData_echo()
      throws TimeoutException, InterruptedException, IOException, ExecutionException {
    assertMultipartEcho("--b\r\nContent-Disp");
  }

  /** Uploads larger than the body cap are truncated on raw bytes and must still go through. */
  @Test
  public void postLargeMultipartFormData_echo()
      throws TimeoutException, InterruptedException, IOException, ExecutionException {
    StringBuilder body =
        new StringBuilder("--b\r\nContent-Disposition: form-data; name=\"f\"\r\n\r\n");
    for (int i = 0; i < 2 * DEFAULT_BODY_MAX_SIZE_BYTES; i++) {
      body.append('x');
    }
    body.append("\r\n--b--\r\n");
    assertMultipartEcho(body.toString());
  }

  private void assertMultipartEcho(String body)
      throws TimeoutException, InterruptedException, IOException, ExecutionException {
    String uri = String.format(ECHO_PATH_FORMAT, testHttpServer.port());

    Response response = doPostRequest(uri, headers, body, "multipart/form-data; boundary=b");

    Assertions.assertEquals(200, response.statusCode);
    Assertions.assertEquals(body, response.body);

    // Always wait for every span of this request, even when the capture is not asserted. A
    // multipart request is now captured by default, so its response body is exported as an extra
    // span. If it arrives after the next test's TEST_WRITER.clear(), it is mistaken for that test's
    // spans and fails it.
    if (!capturesMultipartAsBase64()) {
      drainExportedSpans();
      return;
    }
    TEST_WRITER.waitForTraces(1);
    List<List<Span>> traces = waitForEchoSpans();
    Assertions.assertEquals(1, traces.size());
    Span clientSpan =
        traces.get(0).stream()
            .filter(span -> span.getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT))
            .findFirst()
            .get();

    byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
    byte[] expectedCaptured =
        Arrays.copyOf(bodyBytes, Math.min(bodyBytes.length, DEFAULT_BODY_MAX_SIZE_BYTES));
    Assertions.assertEquals(
        Base64.getEncoder().withoutPadding().encodeToString(expectedCaptured),
        TEST_WRITER.getAttributesMap(clientSpan).get("http.request.body.base64").getStringValue());
    Assertions.assertNull(TEST_WRITER.getAttributesMap(clientSpan).get("http.request.body"));
  }

  private List<List<Span>> waitForEchoSpans() throws TimeoutException, InterruptedException {
    return TEST_WRITER.waitForSpans(
        hasResponseBodySpan ? 2 : 1,
        span ->
            hasResponseBodySpan
                ? span.getKind().equals(Span.SpanKind.SPAN_KIND_SERVER)
                : !span.getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)
                    || span.getAttributesList().stream()
                        .noneMatch(
                            keyValue ->
                                keyValue.getKey().equals("http.url")
                                    && keyValue.getValue().getStringValue().contains("/echo")));
  }

  /**
   * Waits for the spans of the previous request so they cannot leak into the next test. Not finding
   * them is fine, there is nothing to assert here.
   */
  private void drainExportedSpans() throws InterruptedException {
    try {
      TEST_WRITER.waitForTraces(1);
      waitForEchoSpans();
    } catch (TimeoutException ignored) {
      // nothing more to wait for
    }
  }

  @Test
  public void getNoContent()
      throws IOException, TimeoutException, InterruptedException, ExecutionException {
    String uri = String.format(GET_NO_CONTENT_PATH_FORMAT, testHttpServer.port());

    Response response = doGetRequest(uri, headers);

    Assertions.assertEquals(204, response.statusCode);
    Assertions.assertNull(response.body);

    TEST_WRITER.waitForTraces(1);
    List<List<Span>> traces =
        TEST_WRITER.waitForSpans(
            1,
            span ->
                !span.getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)
                    || span.getAttributesList().stream()
                        .noneMatch(
                            keyValue ->
                                keyValue.getKey().equals("http.url")
                                    && keyValue
                                        .getValue()
                                        .getStringValue()
                                        .contains("/get_no_content")));
    Assertions.assertEquals(1, traces.size());
    Assertions.assertEquals(1, traces.get(0).size());
    Span clientSpan = traces.get(0).get(0);

    assertHeaders(clientSpan);
    assertNoBodies(clientSpan);
  }

  @Test
  public void getJson()
      throws IOException, TimeoutException, InterruptedException, ExecutionException {
    String uri = String.format(GET_JSON_PATH_FORMAT, testHttpServer.port());

    Response response = doGetRequest(uri, headers);

    Assertions.assertEquals(200, response.statusCode);
    Assertions.assertEquals(TestHttpServer.GetJsonHandler.RESPONSE_BODY, response.body);

    TEST_WRITER.waitForTraces(1);
    List<List<Span>> traces;
    if (hasResponseBodySpan) {
      traces =
          TEST_WRITER.waitForSpans(
              2, span -> span.getKind().equals(Span.SpanKind.SPAN_KIND_SERVER));
    } else {
      traces =
          TEST_WRITER.waitForSpans(
              1,
              span ->
                  !span.getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)
                      || span.getAttributesList().stream()
                          .noneMatch(
                              keyValue ->
                                  keyValue.getKey().equals("http.url")
                                      && keyValue
                                          .getValue()
                                          .getStringValue()
                                          .contains("/get_json")));
    }

    Assertions.assertEquals(1, traces.size());
    Span clientSpan = traces.get(0).get(0);
    if (hasResponseBodySpan) {
      Assertions.assertEquals(2, traces.get(0).size());
      Span responseBodySpan = traces.get(0).get(1);
      if (traces.get(0).get(1).getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)) {
        clientSpan = traces.get(0).get(1);
        responseBodySpan = traces.get(0).get(0);
      }
      Assertions.assertNull(TEST_WRITER.getAttributesMap(clientSpan).get("http.request.body"));

      Assertions.assertEquals(
          TestHttpServer.GetJsonHandler.RESPONSE_BODY,
          TEST_WRITER
              .getAttributesMap(responseBodySpan)
              .get("http.response.body")
              .getStringValue());
    } else {
      Assertions.assertNull(TEST_WRITER.getAttributesMap(clientSpan).get("http.request.body"));

      Assertions.assertEquals(1, traces.get(0).size());
      Assertions.assertEquals(
          TestHttpServer.GetJsonHandler.RESPONSE_BODY,
          TEST_WRITER.getAttributesMap(clientSpan).get("http.response.body").getStringValue());
    }
  }

  @Test
  public void getGzipResponse()
      throws IOException, TimeoutException, InterruptedException, ExecutionException {
    String uri = String.format(GET_GZIP_FORMAT, testHttpServer.port());
    Response response = doGetRequest(uri, headers);

    Assertions.assertEquals(200, response.statusCode);

    TEST_WRITER.waitForTraces(1);
    List<List<Span>> traces;
    if (hasResponseBodySpan) {
      traces =
          TEST_WRITER.waitForSpans(
              2, span -> span.getKind().equals(Span.SpanKind.SPAN_KIND_SERVER));
    } else {
      traces =
          TEST_WRITER.waitForSpans(
              1,
              span ->
                  !span.getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)
                      || span.getAttributesList().stream()
                          .noneMatch(
                              keyValue ->
                                  keyValue.getKey().equals("http.url")
                                      && keyValue.getValue().getStringValue().contains("/gzip")));
    }

    Assertions.assertEquals(1, traces.size());
    Span clientSpan = traces.get(0).get(0);
    if (hasResponseBodySpan) {
      Assertions.assertEquals(2, traces.get(0).size());
      Span responseBodySpan = traces.get(0).get(1);
      if (traces.get(0).get(1).getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)) {
        responseBodySpan = traces.get(0).get(0);
      }
      Assertions.assertNull(TEST_WRITER.getAttributesMap(clientSpan).get("http.request.body"));

      String respBodyCapturedInSpan =
          TEST_WRITER.getAttributesMap(responseBodySpan).get("http.response.body").getStringValue();
      Assertions.assertEquals(TestHttpServer.GzipHandler.RESPONSE_BODY, respBodyCapturedInSpan);
    } else {
      Assertions.assertNull(TEST_WRITER.getAttributesMap(clientSpan).get("http.request.body"));

      Assertions.assertEquals(1, traces.get(0).size());
      String respBodyCapturedInSpan =
          TEST_WRITER.getAttributesMap(clientSpan).get("http.response.body").getStringValue();
      Assertions.assertEquals(TestHttpServer.GzipHandler.RESPONSE_BODY, respBodyCapturedInSpan);
    }
  }

  @Test
  public void verifyServiceNameHeader()
      throws IOException, TimeoutException, InterruptedException, ExecutionException {
    String uri = String.format(VERIFY_HEADERS_FORMAT, testHttpServer.port());

    Response response = doGetRequest(uri, headers);

    Assertions.assertEquals(200, response.statusCode);
    Assertions.assertTrue(
        response.body.contains(TestHttpServer.HeaderVerificationHandler.SERVICE_NAME_HEADER_KEY),
        "Response should indicate that the service name header was received");
    // The response format is
    // {"received_header":"ta-client-servicename","header_value":"ACTUAL_VALUE"}
    Assertions.assertTrue(
        response.body.contains("received_header"),
        "Response should confirm that headers were processed");
    Assertions.assertTrue(
        response.body.contains("header_value"),
        "Response should include the header value that was sent");

    TEST_WRITER.waitForTraces(1);
    List<List<Span>> traces;
    if (hasResponseBodySpan) {
      traces =
          TEST_WRITER.waitForSpans(
              2, span -> span.getKind().equals(Span.SpanKind.SPAN_KIND_SERVER));
    } else {
      traces =
          TEST_WRITER.waitForSpans(
              1,
              span ->
                  !span.getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)
                      || span.getAttributesList().stream()
                          .noneMatch(
                              keyValue ->
                                  keyValue.getKey().equals("http.url")
                                      && keyValue
                                          .getValue()
                                          .getStringValue()
                                          .contains("/verify_headers")));
    }

    Assertions.assertEquals(1, traces.size());
    Span clientSpan = traces.get(0).get(0);
    if (hasResponseBodySpan) {
      Assertions.assertEquals(2, traces.get(0).size());
      Span responseBodySpan = traces.get(0).get(1);
      if (traces.get(0).get(1).getKind().equals(Span.SpanKind.SPAN_KIND_CLIENT)) {
        responseBodySpan = traces.get(0).get(0);
        clientSpan = traces.get(0).get(1);
      }

      Assertions.assertNull(TEST_WRITER.getAttributesMap(clientSpan).get("http.response.body"));

      Assertions.assertTrue(
          TEST_WRITER
              .getAttributesMap(responseBodySpan)
              .get("http.response.body")
              .getStringValue()
              .contains("received_header"),
          "Response body should confirm that echo headers reached server");

    } else {
      String clientServiceNameResponseHeaderKey =
          "http.response.header."
              + TestHttpServer.HeaderVerificationHandler.HEADER_ECHO_PREFIX
              + TestHttpServer.HeaderVerificationHandler.SERVICE_NAME_HEADER_KEY;
      Assertions.assertEquals(
          TEST_WRITER
              .getAttributesMap(clientSpan)
              .get(clientServiceNameResponseHeaderKey)
              .getStringValue(),
          "unknown");
    }
  }

  private void assertHeaders(Span span) {
    Assertions.assertEquals(
        TestHttpServer.RESPONSE_HEADER_VALUE,
        TEST_WRITER
            .getAttributesMap(span)
            .get("http.response.header." + TestHttpServer.RESPONSE_HEADER_NAME)
            .getStringValue());
    Assertions.assertEquals(
        HEADER_VALUE,
        TEST_WRITER
            .getAttributesMap(span)
            .get("http.request.header." + HEADER_NAME)
            .getStringValue());
  }

  private void assertRequestAndResponseBody(Span span, String requestBody, String responseBody) {
    Assertions.assertEquals(
        requestBody, TEST_WRITER.getAttributesMap(span).get("http.request.body").getStringValue());
    Assertions.assertEquals(
        responseBody,
        TEST_WRITER.getAttributesMap(span).get("http.response.body").getStringValue());
  }

  private void assertBodies(
      Span clientSpan, Span responseBodySpan, String requestBody, String responseBody) {
    Assertions.assertEquals(
        requestBody,
        TEST_WRITER.getAttributesMap(clientSpan).get("http.request.body").getStringValue());
    Assertions.assertEquals(
        responseBody,
        TEST_WRITER.getAttributesMap(responseBodySpan).get("http.response.body").getStringValue());
  }

  private void assertNoBodies(Span span) {
    Assertions.assertNull(TEST_WRITER.getAttributesMap(span).get("http.response.body"));
    Assertions.assertNull(TEST_WRITER.getAttributesMap(span).get("http.request.body"));
  }

  public static String readInputStream(InputStream inputStream) throws IOException {
    StringBuilder textBuilder = new StringBuilder();

    try (BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(inputStream, Charset.forName(StandardCharsets.UTF_8.name())))) {
      int c;
      while ((c = reader.read()) != -1) {
        textBuilder.append((char) c);
      }
    }
    return textBuilder.toString();
  }

  public static class Response {
    String body;
    int statusCode;

    public Response(String body, int statusCode) {
      this.body = body;
      this.statusCode = statusCode;
    }
  }
}
