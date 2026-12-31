## Requirements

Java 17 or later is required. The sample uses the Scala 2.13 artifacts of Pekko.

The sample depends on Pekko Projection 2.0.0, the first version with the gRPC module. Until that is released, use a
[snapshot version](https://repository.apache.org/content/groups/snapshots/org/apache/pekko/pekko-projection-grpc_2.13/)
or run `sbt publishM2` in the root directory of this repository, and pass the version when running the sample:

```shell
mvn compile exec:exec -Dpekko-projection.version=<version> -DAPP_CONFIG=local1.conf
```

## Database

To keep things simple, the sample only supports PostgreSQL. You should be able to adjust the SQL script in `ddl-scripts` to
suit your own preferred database, if it is supported by Pekko Persistence R2DBC and Pekko Projection R2DBC. You also have to
change the R2DBC driver dependency, and the `dialect` and `connection-factory` settings of `pekko.persistence.r2dbc` in
`src/main/resources/persistence.conf`.

## Running the sample code

1. Start a local PostgreSQL server on default port 5432. The included `docker-compose.yml` starts everything required for running locally. Note that for convenience this service and the shopping cart service is sharing the same database, in an actual service consuming events the consuming services are expected to have their own separate databases.

    ```shell
    docker compose up --wait

    # creates the tables needed for Pekko Persistence
    # as well as the offset store table for Pekko Projection
    docker exec -i postgres_db psql -U postgres -t < ddl-scripts/create_tables.sql
    ```

2. Start a first node:

    ```shell
    mvn compile exec:exec -DAPP_CONFIG=local1.conf
    ```

3. Start `shopping-cart-service` and add item to cart

4. Notice the log output in the terminal of the `shopping-analytics-service`
