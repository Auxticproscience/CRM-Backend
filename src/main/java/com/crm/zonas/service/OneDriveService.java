package com.crm.zonas.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import java.time.Duration;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Conecta con Microsoft Graph API usando Client Credentials (sin login de usuario).
 * Requiere una App Registration en Azure AD con permiso Files.Read.All.
 */
@Service
public class OneDriveService {

    private static final Logger log = LoggerFactory.getLogger(OneDriveService.class);

    @Value("${azure.tenant-id}")
    private String tenantId;

    @Value("${azure.client-id}")
    private String clientId;

    @Value("${azure.client-secret}")
    private String clientSecret;

    @Value("${onedrive.user-id}")
    private String userId;

    @Value("${onedrive.folder-path}")
    private String folderPath;

    private final RestTemplate restTemplate;

    public OneDriveService() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(10));
        factory.setReadTimeout(Duration.ofSeconds(120));
        this.restTemplate = new RestTemplate(factory);
    }
    private final ObjectMapper mapper = new ObjectMapper();

    public String obtenerToken() throws Exception {
        String url = "https://login.microsoftonline.com/" + tenantId + "/oauth2/v2.0/token";

        MultiValueMap<String, String> body = new LinkedMultiValueMap<>();
        body.add("grant_type", "client_credentials");
        body.add("client_id", clientId);
        body.add("client_secret", clientSecret);
        body.add("scope", "https://graph.microsoft.com/.default");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

        ResponseEntity<String> response = restTemplate.exchange(
                url, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);

        JsonNode json = mapper.readTree(response.getBody());
        JsonNode accessToken = json.get("access_token");
        if (accessToken == null || accessToken.asText().isBlank()) {
            throw new IllegalStateException("Microsoft Graph no devolvió access_token");
        }

        return accessToken.asText();
    }

    public record ArchivoOneDrive(
            String id,
            String nombre,
            OffsetDateTime ultimaModificacion
    ) {}

    /**
     * Lista los .xlsx de la carpeta. Se conserva lastModifiedDateTime para que
     * el scheduler procese únicamente el snapshot más reciente de cada tipo.
     */
    public List<ArchivoOneDrive> listarArchivosXlsx(String token) throws Exception {
        String url = "https://graph.microsoft.com/v1.0/users/"
                + userId + "/drive/root:/" + folderPath + ":/children"
                + "?$select=id,name,lastModifiedDateTime,file";

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);

        ResponseEntity<String> response = restTemplate.exchange(
                url, HttpMethod.GET, new HttpEntity<>(headers), String.class);

        JsonNode root = mapper.readTree(response.getBody());
        JsonNode items = root.get("value");

        List<ArchivoOneDrive> archivos = new ArrayList<>();
        if (items != null && items.isArray()) {
            for (JsonNode item : items) {
                String nombre = item.path("name").asText("");
                if (!item.has("file") || !nombre.toLowerCase().endsWith(".xlsx")) {
                    continue;
                }

                OffsetDateTime modificacion = null;
                String rawDate = item.path("lastModifiedDateTime").asText("");
                if (!rawDate.isBlank()) {
                    try {
                        modificacion = OffsetDateTime.parse(rawDate);
                    } catch (Exception e) {
                        log.warn("No se pudo interpretar lastModifiedDateTime de {}: {}",
                                nombre, rawDate);
                    }
                }

                archivos.add(new ArchivoOneDrive(
                        item.path("id").asText(),
                        nombre,
                        modificacion
                ));
            }
        }

        archivos.sort(Comparator.comparing(
                ArchivoOneDrive::ultimaModificacion,
                Comparator.nullsLast(Comparator.reverseOrder())
        ));

        log.info("Archivos .xlsx encontrados en OneDrive: {}", archivos.size());
        return archivos;
    }

    public byte[] descargarArchivo(String token, String itemId) throws Exception {
        String url = "https://graph.microsoft.com/v1.0/users/" + userId
                + "/drive/items/" + itemId + "/content";

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);

        ResponseEntity<byte[]> response = restTemplate.exchange(
                url, HttpMethod.GET, new HttpEntity<>(headers), byte[].class);

        byte[] body = response.getBody();
        if (body == null || body.length == 0) {
            throw new IllegalStateException("El archivo descargado desde OneDrive está vacío");
        }
        return body;
    }
}
