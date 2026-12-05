# Transit Data Manager

[![Join the chat at https://matrix.to/#/#transit-data-tools:gitter.im](https://badges.gitter.im/repo.png)](https://matrix.to/#/#transit-data-tools:gitter.im)

The core application for IBI Group's TRANSIT-Data-Tools suite.

## Documentation

The [ColombiaTransit Datatools documentation](https://colombiatransit.github.io/datatools-ui/)
covers the UI and server stack. See the [deployment guide source](https://github.com/ColombiaTransit/datatools-ui/blob/dev/docs/dev/deployment.md)
for Portainer, Traefik, Keycloak, and database setup.

The server builds and runs on JDK 21. Maven targets Java 11 source syntax
and bytecode for application and test code.

## Docker Image
The easiest way to get `datatools-server` running is to use the provided `Dockerfile` and `docker-compose.yml`. The `docker-compose.yml` includes both database servers that are needed. Edit the supplied configurations in the `configurations` directory to ensure the server starts correctly. Once this is done running `docker-compose up` will start Datatools and all required database servers.

## Enable Mobility Database synchronization

The Mobility Database extension is disabled by default. It imports active
GTFS feed sources from the catalog. Set the project's geographic bounds to
limit the sync to feeds whose coverage intersects the project area. Without
bounds, the sync queries the full active GTFS catalog.

1. Sign in to [Mobility Database](https://mobilitydatabase.org/) and copy the
   refresh token from **Account Details**. Datatools exchanges it for an access
   token when it synchronizes. See the [Mobility Database API setup guide](https://github.com/MobilityData/mobility-feed-api/blob/main/README.md#registering-for-an-account).
2. In the active `server.yml`, add `mobilitydatabase` under the existing
   `extensions` section.

   ```yaml
   extensions:
     mobilitydatabase:
       enabled: true
   ```

   The container reads `/config/server.yml`. With this repository's Compose
   file, edit `configurations/default/server.yml` on the host. For the
   [Datatools UI stack](https://github.com/ColombiaTransit/datatools-ui#server-configuration-volume),
   update the active file in the `dt-server-config` volume.
3. Set `MOBILITY_DATABASE_REFRESH_TOKEN` in the `datatools-server` process
   environment. The Compose file passes it through from the shell or the
   stack environment. Keep the token out of `server.yml` and version control.
4. Recreate the server container to load the configuration and environment.
   With this repository's Compose file, run
   `docker compose up -d --force-recreate datatools-server`. The server log
   should show `Registering Mobility Database Resource`.
5. With a UI build that supports the extension, sign in with project edit
   access and select **Actions → Sync from Mobility Database** on the project
   page. Check the project's feed list after the sync completes.

## OIDC login preview

The server has an opt-in OpenID Connect mode. It uses a Datatools session
cookie to authenticate the protected manager and editor API, and reads
permissions from MongoDB for each request. Use an OIDC-capable Datatools UI
with this mode. With OIDC disabled, the API uses its existing authentication
configuration.

For a walkthrough with a separately hosted Keycloak instance, see
[Configure a Keycloak client for Datatools](docs/keycloak-setup.md).

1. Create a confidential OIDC client with Authorization Code flow, S256 PKCE
   and RS256 ID tokens. Register the exact redirect URI
   `<application.public_url>/api/auth/oidc/callback`.
2. Set `OIDC_ENABLED=true`, `OIDC_ISSUER` (the issuer URL, such as a Keycloak realm)
   and `OIDC_CLIENT_ID` in the server environment or its `env.yml`. Provide
   `OIDC_CLIENT_SECRET` through the server process environment.
3. Set `application.public_url` to the UI and API's shared origin. Serve that
   origin and the issuer over HTTPS. HTTP loopback URLs are supported for local
   development.

Open `/api/auth/oidc/login` at that origin to start login. The callback redirects
back to the origin. `GET /api/auth/oidc/session` returns the current identity
and its session expiry. `POST /api/auth/oidc/logout` requires the matching
browser Origin header and removes the local session. It does not end the
provider's SSO session. OIDC access, refresh and ID tokens are kept out of
the browser and MongoDB.

### Assign project and feed access

Sign in with the intended first administrator and read `user.subject` from
`GET /api/auth/oidc/session`. Set `OIDC_ADMIN_SUBJECT` on the server to that
exact subject from the configured issuer and restart the server. Datatools
uses the provider's subject identifier for this check. The user's email
address has no effect on their rights.

Other users appear after their first login, with no grants. An administrator
can list these users through `GET /api/auth/oidc/users`. If the response includes
a `next` cursor, pass it as `?after=<cursor>` for the next page. To read or
replace all grants for one user, use `GET` or `PUT` at
`/api/auth/oidc/users/<user.id>/grants`. Send the PUT request with the
administrator's session and an `Origin` header matching `application.public_url`.

```json
{
  "grants": [
    {"projectId": "project-id", "role": "viewer"},
    {"projectId": "project-id", "feedId": "feed-id", "role": "editor"}
  ]
}
```

A grant without a `feedId` applies to every feed in the project. Supported roles
are `viewer`, `editor`, `feed-manager`, `approver` and `project-admin`. These
map to the corresponding Datatools permissions. Project administrators manage
the entire project. To revoke all assignments, send `{"grants":[]}`.
The session endpoint returns the current grants under `permissions`.
Clients can detect the active mode through `authMode: "oidc"` in the public
app info response. Send API requests from the configured Datatools origin
with the session cookie. Requests that change data must establish that origin.
The legacy Auth0 user administration endpoints and Auth0-backed email
subscriptions are unavailable in OIDC mode.

## Getting in touch

We have a Gitter [space](https://matrix.to/#/#transit-data-tools:gitter.im) for the full TRANSIT-Data-Tools project where you can post questions and comments.
