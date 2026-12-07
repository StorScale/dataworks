package io.storscale.gc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The tables taken over and their folders, as platformd says (GET /internal/gc/taken-over), asked
 * as the catalog's service account. When platformd can't say, none are: the GC then cleans the
 * warehouse alone, and leaves every table in another store as it is.
 */
public final class TakenOver {
  private static final Logger LOGGER = LoggerFactory.getLogger(TakenOver.class);
  private static final ObjectMapper JSON = new ObjectMapper();

  private TakenOver() {}

  /** The folders of the tables taken over; none when platformd can't be asked. */
  public static List<String> folders(
      String url, String tokenEndpoint, String clientId, String clientSecret) {
    List<String> out = new ArrayList<>();
    if (url == null || url.isBlank()) {
      LOGGER.info("dataworks: no platform to ask (--taken-over-url): no table taken over is cleaned");
      return out;
    }
    try {
      HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
      String form =
          "grant_type=client_credentials&client_id="
              + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
              + "&client_secret="
              + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
      HttpResponse<String> tok =
          http.send(
              HttpRequest.newBuilder(URI.create(tokenEndpoint))
                  .timeout(Duration.ofSeconds(30))
                  .header("Content-Type", "application/x-www-form-urlencoded")
                  .POST(HttpRequest.BodyPublishers.ofString(form))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      if (tok.statusCode() != 200) {
        throw new IllegalStateException("the token endpoint said HTTP " + tok.statusCode());
      }
      String token = JSON.readTree(tok.body()).path("access_token").asText("");
      HttpResponse<String> res =
          http.send(
              HttpRequest.newBuilder(URI.create(url))
                  .timeout(Duration.ofSeconds(60))
                  .header("Authorization", "Bearer " + token)
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      if (res.statusCode() != 200) {
        throw new IllegalStateException(url + " said HTTP " + res.statusCode() + ": " + res.body());
      }
      JsonNode body = JSON.readTree(res.body());
      for (JsonNode t : body.path("tables")) {
        for (JsonNode f : t.path("folders")) {
          out.add(f.asText());
        }
        LOGGER.info("dataworks: {} was taken over: cleaned where its files are", t.path("table").asText());
      }
      for (JsonNode e : body.path("errors")) {
        LOGGER.warn("dataworks: left alone, its folders unknown: {}", e.asText());
      }
      return out;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException(e);
    } catch (Exception e) {
      LOGGER.warn(
          "dataworks: couldn't ask the platform which tables were taken over ({}): none is cleaned this time",
          e.toString());
      return new ArrayList<>();
    }
  }
}
