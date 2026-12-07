# The platform's Nessie GC: Nessie's own image, with its gc command cleaning
# only the platform's own tables (src/io/storscale/gc): those in the warehouse,
# and those taken over, in their stores with the stores' keys. Adopted tables,
# another platform's files, are left alone. Every other command is Nessie's.
ARG NESSIE_GC=ghcr.io/projectnessie/nessie-gc:0.108.8

FROM ${NESSIE_GC} AS nessie

FROM eclipse-temurin:21-jdk AS build
COPY --from=nessie /nessie-gc.jar /nessie-gc.jar
COPY src /gc/src
COPY test /gc/test
# Compiled against Nessie's jar, and checked before it's packed (no test
# framework there: Checks is the tests).
RUN set -e; \
    javac -proc:none --release 21 -cp /nessie-gc.jar -d /out $(find /gc -name '*.java'); \
    s=0; java -cp /nessie-gc.jar:/out io.storscale.gc.Checks > /checks.txt 2>&1 || s=$?; \
    grep -E '^(ok|FAIL|all ok|[0-9]+ failed)' /checks.txt || true; \
    [ "$s" -eq 0 ] || { tail -40 /checks.txt; exit 1; }; \
    rm /out/io/storscale/gc/Checks.class; \
    jar cf /dataworks-gc.jar -C /out .

FROM ${NESSIE_GC}
COPY --from=build /dataworks-gc.jar /dataworks-gc.jar
ENTRYPOINT ["java", "-cp", "/nessie-gc.jar:/dataworks-gc.jar", "io.storscale.gc.Main"]
