package io.oneko.helm.oci;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.apache.http.Header;
import org.apache.http.HttpHeaders;
import org.apache.http.HttpStatus;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.oneko.docker.v2.AuthorizationHeader;
import io.oneko.helm.HelmRegistry;
import io.oneko.helm.HelmRegistryException;
import io.oneko.helmapi.api.OciRegistryUrl;
import io.oneko.helmapi.model.Chart;
import lombok.extern.slf4j.Slf4j;

/**
 * Talks to the OCI distribution API (<a href="https://docs.docker.com/registry/spec/api/">spec</a>) of a helm OCI
 * registry directly, since the helm CLI itself offers no way to discover charts in an OCI registry (unlike classic
 * repos, which can be searched via their index.yaml).
 */
@Slf4j
public class OciHelmRegistryClient implements AutoCloseable {

	private static final String HELM_CHART_CONFIG_MEDIA_TYPE = "application/vnd.cncf.helm.config.v1+json";
	private static final String MANIFEST_ACCEPT_HEADER = "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json";
	private static final int TAGS_PAGE_SIZE = 1000;
	/**
	 * Helm chart versions have to be SemVer 2. Since '+' isn't allowed in OCI tags, helm pushes build metadata with
	 * a '_' instead. Anything else (e.g. cosign signatures tagged sha256-....sig) can't be a chart version.
	 */
	private static final Pattern CHART_VERSION_TAG = Pattern.compile("^v?\\d+\\.\\d+\\.\\d+(-[0-9A-Za-z.-]+)?(_[0-9A-Za-z.-]+)?$");

	private final String host;
	private final String baseUrl;
	private final String repositoryPathPrefix;
	private final String username;
	private final String password;
	private final ObjectMapper objectMapper;
	private final CloseableHttpClient httpClient = HttpClients.createDefault();
	private final Map<String, String> authHeadersByScope = new HashMap<>();
	private String staticAuthHeader;

	public OciHelmRegistryClient(HelmRegistry registry, ObjectMapper objectMapper) {
		this.objectMapper = objectMapper;
		this.username = registry.getUsername();
		this.password = registry.getPassword();

		OciRegistryUrl registryUrl = OciRegistryUrl.resolve(registry.getUrl());
		this.host = registryUrl.host();
		this.repositoryPathPrefix = registryUrl.repositoryPathPrefix();
		this.baseUrl = (registryUrl.plainHttp() ? "http://" : "https://") + host;
	}

	/**
	 * Combines a chart path given relative to this registry's URL (i.e. what a user would type after the configured
	 * registry URL to reference a chart) with this registry's own path prefix into a repository path relative to the
	 * registry host, as used by the rest of this client's methods.
	 */
	public String resolveRepositoryPath(String chartPath) {
		String cleanedChartPath = StringUtils.strip(StringUtils.defaultString(chartPath), "/");
		if (repositoryPathPrefix.isEmpty()) {
			return cleanedChartPath;
		}
		return cleanedChartPath.isEmpty() ? repositoryPathPrefix : repositoryPathPrefix + "/" + cleanedChartPath;
	}

	/**
	 * Lists all repositories below this registry's configured path prefix via the (optional) catalog endpoint.
	 * Returns an empty list, rather than failing, if the registry does not support that endpoint (e.g. Docker Hub,
	 * GHCR and ECR do not implement it) - use {@link #resolveRepositoryPath(String)} with a known chart path instead
	 * in that case.
	 */
	public List<String> listChartRepositories() {
		Optional<JsonNode> catalog = tryGet("/v2/_catalog?n=10000", "registry:catalog:*");
		if (catalog.isEmpty()) {
			return List.of();
		}
		List<String> repositories = new ArrayList<>();
		catalog.get().path("repositories").forEach(node -> repositories.add(node.asText()));

		if (repositoryPathPrefix.isEmpty()) {
			return repositories;
		}
		return repositories.stream()
				.filter(repo -> repo.equals(repositoryPathPrefix) || repo.startsWith(repositoryPathPrefix + "/"))
				.collect(Collectors.toList());
	}

	/**
	 * Lists all helm chart versions found in the given repository (a path relative to the registry host, as returned
	 * by {@link #listChartRepositories()} or {@link #resolveRepositoryPath(String)}). Returns an empty list if the
	 * repository doesn't contain helm charts (e.g. it holds container images).
	 */
	public List<Chart> listChartsIn(String repositoryPath) throws HelmRegistryException {
		List<String> versionTags = getTags(repositoryPath).stream()
				.filter(tag -> CHART_VERSION_TAG.matcher(tag).matches())
				.toList();
		if (versionTags.isEmpty() || !isHelmChart(repositoryPath, versionTags.get(0))) {
			return List.of();
		}

		String chartReference = "oci://" + host + "/" + repositoryPath;
		return versionTags.stream()
				.map(tag -> new Chart(chartReference, tag.replace('_', '+'), null, null))
				.collect(Collectors.toList());
	}

	private List<String> getTags(String repositoryPath) throws HelmRegistryException {
		String scope = "repository:" + repositoryPath + ":pull";
		List<String> tags = new ArrayList<>();
		String path = "/v2/" + repositoryPath + "/tags/list?n=" + TAGS_PAGE_SIZE;
		while (path != null) {
			JsonResponse page = get(path, scope, "application/json");
			page.body().path("tags").forEach(node -> tags.add(node.asText()));
			path = page.nextPath();
		}
		return tags;
	}

	private boolean isHelmChart(String repositoryPath, String tag) throws HelmRegistryException {
		JsonNode manifest = get("/v2/" + repositoryPath + "/manifests/" + tag, "repository:" + repositoryPath + ":pull", MANIFEST_ACCEPT_HEADER).body();
		String configMediaType = manifest.path("config").path("mediaType").asText();
		if (!HELM_CHART_CONFIG_MEDIA_TYPE.equals(configMediaType)) {
			log.debug("{} doesn't contain helm charts, the manifest config media type of {} is '{}' instead of '{}'",
					repositoryPath, tag, configMediaType, HELM_CHART_CONFIG_MEDIA_TYPE);
			return false;
		}
		return true;
	}

	@Override
	public void close() throws IOException {
		httpClient.close();
	}

	private Optional<JsonNode> tryGet(String path, String scope) {
		try {
			return Optional.of(get(path, scope, "application/json").body());
		} catch (HelmRegistryException e) {
			log.debug("OCI registry {} does not support {}: {}", baseUrl, path, e.getMessage());
			return Optional.empty();
		}
	}

	/**
	 * @param nextPath the path of the next page as announced by the response's Link header (see the
	 *                 <a href="https://github.com/opencontainers/distribution-spec/blob/main/spec.md#listing-tags">pagination spec</a>), or null if there is none
	 */
	private record JsonResponse(JsonNode body, String nextPath) {
	}

	private JsonResponse get(String path, String scope, String accept) throws HelmRegistryException {
		try {
			String authHeader = staticAuthHeader != null ? staticAuthHeader : authHeadersByScope.get(scope);
			try (CloseableHttpResponse response = executeGet(path, accept, authHeader)) {
				if (response.getStatusLine().getStatusCode() == HttpStatus.SC_UNAUTHORIZED) {
					String newAuthHeader = resolveAuthFromChallenge(response, scope);
					if (newAuthHeader == null) {
						throw toException(path, response);
					}
					try (CloseableHttpResponse retry = executeGet(path, accept, newAuthHeader)) {
						return parseJsonOrThrow(path, retry);
					}
				}
				return parseJsonOrThrow(path, response);
			}
		} catch (IOException e) {
			throw new HelmRegistryException("failed to call OCI registry endpoint " + baseUrl + path + ": " + e.getMessage(), e);
		}
	}

	private CloseableHttpResponse executeGet(String path, String accept, String authorizationHeaderValue) throws IOException {
		HttpGet request = new HttpGet(baseUrl + path);
		request.addHeader(HttpHeaders.ACCEPT, accept);
		if (authorizationHeaderValue != null) {
			request.addHeader(AuthorizationHeader.KEY, authorizationHeaderValue);
		}
		return httpClient.execute(request);
	}

	private JsonResponse parseJsonOrThrow(String path, CloseableHttpResponse response) throws IOException, HelmRegistryException {
		String body = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
		int status = response.getStatusLine().getStatusCode();
		if (status < 200 || status >= 300) {
			throw new HelmRegistryException("OCI registry endpoint " + baseUrl + path + " returned status " + status + ": " + body);
		}
		Header link = response.getFirstHeader("Link");
		String nextPath = link != null && StringUtils.contains(link.getValue(), "rel=\"next\"")
				? StringUtils.substringBetween(link.getValue(), "<", ">")
				: null;
		return new JsonResponse(objectMapper.readTree(body), nextPath);
	}

	private HelmRegistryException toException(String path, CloseableHttpResponse response) {
		return new HelmRegistryException("OCI registry endpoint " + baseUrl + path + " requires authentication we could not satisfy (status "
				+ response.getStatusLine().getStatusCode() + ")");
	}

	/**
	 * Resolves an Authorization header value to retry a request with, based on the registry's WWW-Authenticate
	 * challenge. Supports the token based bearer auth flow described in
	 * <a href="https://docs.docker.com/registry/spec/auth/token/">the docker token authentication spec</a> (used by
	 * most hosted registries), as well as plain Basic auth (used e.g. by a bare, htpasswd-protected
	 * <a href="https://hub.docker.com/_/registry">registry:2</a> container, as is common for local development).
	 */
	private String resolveAuthFromChallenge(CloseableHttpResponse unauthorizedResponse, String scope) throws IOException {
		Header[] authHeaders = unauthorizedResponse.getHeaders(HttpHeaders.WWW_AUTHENTICATE);
		if (authHeaders.length == 0) {
			return null;
		}
		String headerValue = authHeaders[0].getValue();

		if (StringUtils.startsWithIgnoreCase(headerValue, "Basic")) {
			if (StringUtils.isBlank(username)) {
				return null;
			}
			staticAuthHeader = AuthorizationHeader.basic(username, password);
			return staticAuthHeader;
		}

		if (!StringUtils.startsWithIgnoreCase(headerValue, "Bearer")) {
			return null;
		}
		String realm = StringUtils.substringBetween(headerValue, "realm=\"", "\"");
		String service = StringUtils.substringBetween(headerValue, "service=\"", "\"");
		if (realm == null) {
			return null;
		}

		StringBuilder tokenUrl = new StringBuilder(realm).append("?scope=").append(scope);
		if (service != null) {
			tokenUrl.append("&service=").append(service);
		}
		HttpGet tokenRequest = new HttpGet(tokenUrl.toString());
		if (StringUtils.isNotBlank(username)) {
			tokenRequest.addHeader(AuthorizationHeader.KEY, AuthorizationHeader.basic(username, password));
		}
		try (CloseableHttpResponse tokenResponse = httpClient.execute(tokenRequest)) {
			if (tokenResponse.getStatusLine().getStatusCode() != HttpStatus.SC_OK) {
				return null;
			}
			JsonNode json = objectMapper.readTree(EntityUtils.toString(tokenResponse.getEntity(), StandardCharsets.UTF_8));
			JsonNode tokenNode = json.has("token") ? json.get("token") : json.get("access_token");
			if (tokenNode == null) {
				return null;
			}
			String authHeader = AuthorizationHeader.bearer(tokenNode.asText());
			authHeadersByScope.put(scope, authHeader);
			return authHeader;
		}
	}

}
