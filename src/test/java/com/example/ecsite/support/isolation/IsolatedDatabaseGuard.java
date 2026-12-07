package com.example.ecsite.support.isolation;

import java.net.URI;
import java.sql.DriverManager;
import java.util.*;
import org.springframework.core.env.Environment;
import org.testcontainers.DockerClientFactory;

/** Runs before application DataSource/Flyway beans. Never probes an unverified address. */
public final class IsolatedDatabaseGuard {
    private IsolatedDatabaseGuard() {}
    public record Connection(String url,String user,String password) {
        @Override public String toString() { return "Connection[redacted]"; }
    }
    public record Address(String host,int port,String database) {}
    public static Address address(String url) {
        try {
            if(url==null || !url.startsWith("jdbc:postgresql://")) throw rejected();
            URI uri=new URI(url.substring(5));
            String path=uri.getRawPath();
            if(uri.getUserInfo()!=null || uri.getRawQuery()!=null && !uri.getRawQuery().equals("loggerLevel=OFF") || uri.getFragment()!=null || path==null
                || !path.matches("/[A-Za-z0-9_]+") || uri.getHost()==null || uri.getPort()<1)
                throw rejected();
            String name=path.substring(1);
            if(name.equals("ecsite_test")) {
                if(!uri.getHost().equals("127.0.0.1") || uri.getPort()!=5432) throw rejected();
            } else if(uri.getPort()==5432 || Set.of("ecsite","ecsite_test","postgres","template0","template1").contains(name.toLowerCase(Locale.ROOT))) throw rejected();
            return new Address(uri.getHost(),uri.getPort(),name);
        } catch(Exception e) { throw rejected(); }
    }
    public static void same(Connection datasource,Connection flyway) {
        address(datasource.url());address(flyway.url());
        if(datasource.user()==null || datasource.user().isBlank() || datasource.password()==null || datasource.password().isBlank()
            || !datasource.equals(flyway)) throw rejected();
    }
    /** Validates facts only; never opens JDBC or initializes Docker. */
    static Connection configuration(Environment env) {
        if(!Arrays.asList(env.getActiveProfiles()).contains("test")) throw rejected();
        var ds=new Connection(env.getProperty("spring.datasource.url"),env.getProperty("spring.datasource.username"),env.getProperty("spring.datasource.password"));
        var fw=new Connection(env.getProperty("spring.flyway.url"),env.getProperty("spring.flyway.user"),env.getProperty("spring.flyway.password"));
        same(ds,fw);
        String mode=env.getProperty("ecsite.test.database-mode","shared");
        if(mode.equals("shared")) requireShared(ds);
        else if(mode.equals("testcontainers")) {
            if(address(ds.url()).database().equals("ecsite_test")) throw rejected();
        } else throw rejected();
        return ds;
    }
    static void requireShared(Connection connection) {
        Address target=address(connection.url());
        if(!target.host().equals("127.0.0.1") || target.port()!=5432
            || !target.database().equals("ecsite_test") || !"ecuser".equals(connection.user())
            || connection.password()==null || connection.password().isBlank()) throw rejected();
    }
    static void assertConnected(Connection expected,java.sql.Connection connection) throws java.sql.SQLException {
        Address target=address(expected.url());
        connection.setReadOnly(true);
        try(var statement=connection.createStatement();var result=statement.executeQuery("select current_database(), current_user")) {
            if(!result.next() || !target.database().equals(result.getString(1)) || !expected.user().equals(result.getString(2))) throw rejected();
        }
    }
    /** PostgreSQL 17 from Docker Hub, or the same image with a movable clock (Feature154-D1, ShiftableClockPostgres). */
    static boolean testPostgresImage(String image) {
        return image!=null && (image.matches("(?:docker.io/library/)?postgres:17(?:\\..*)?")
            || image.equals(com.example.ecsite.support.ShiftableClockPostgres.IMAGE));
    }
    public static void verify(Environment env) {
        String stage="CONFIGURATION";
        Connection ds=null;
        try {
            ds=configuration(env);
            Address target=address(ds.url());
            if(env.getProperty("ecsite.test.database-mode","shared").equals("testcontainers")) {
                stage="DOCKER_HOST";
                String dockerHost=DockerClientFactory.instance().dockerHostIpAddress();
                if(!target.host().equals(dockerHost) && !(Set.of("localhost","127.0.0.1","::1").contains(target.host())
                    && Set.of("localhost","127.0.0.1","::1").contains(dockerHost))) throw rejected();
                stage="CONTAINER_PROVENANCE";
                var docker=DockerClientFactory.instance().client();
                String matched=null;
                for(var c:docker.listContainersCmd().exec()) {
                    if(!"true".equals(c.getLabels().get("org.testcontainers")) || !testPostgresImage(c.getImage())) continue;
                    boolean port=Arrays.stream(c.getPorts()).anyMatch(p->Integer.valueOf(5432).equals(p.getPrivatePort()) && Integer.valueOf(target.port()).equals(p.getPublicPort()));
                    if(port) { if(matched!=null) throw rejected(); matched=c.getId(); }
                }
                if(matched==null) throw rejected();
                stage="CONTAINER_ENVIRONMENT";
                var container=docker.inspectContainerCmd(matched).exec();
                var settings=Arrays.asList(container.getConfig().getEnv());
                if(!settings.contains("POSTGRES_DB="+target.database()) || !settings.contains("POSTGRES_USER="+ds.user())
                    || !settings.contains("POSTGRES_PASSWORD="+ds.password())) throw rejected();
            }
            stage="READ_ONLY_CONNECTION";
            var props=new Properties();props.setProperty("user",ds.user());props.setProperty("password",ds.password());
            props.setProperty("connectTimeout",TIMEOUT_SECONDS);props.setProperty("socketTimeout",TIMEOUT_SECONDS);
            try(var connection=DriverManager.getConnection(ds.url(),props)) { assertConnected(ds,connection); }
        } catch(Exception e) {
            throw new IllegalStateException("Test database verification failed at "+stage+" ("+describe(e,ds)+"); no fallback is permitted");
        }
    }
    /** Feature157-E1: seconds to connect and to wait for an answer when checking a test database (was 3). */
    static final String TIMEOUT_SECONDS="10";
    /**
     * Feature157-E1: why a check stopped, without the connection facts. Lists each cause as its class, SQLState and
     * message, with the URL, user and password of every given connection replaced, on one line.
     */
    public static String describe(Throwable failure,Connection... known) {
        var parts=new ArrayList<String>();var seen=Collections.newSetFromMap(new IdentityHashMap<Throwable,Boolean>());
        for(Throwable t=failure;t!=null && parts.size()<5 && seen.add(t);t=t.getCause()) {
            String part=t.getClass().getSimpleName();
            if(t instanceof java.sql.SQLException sql && sql.getSQLState()!=null) part+="[SQLState="+sql.getSQLState()+"]";
            String message=redact(t.getMessage(),known);
            if(!message.isEmpty()) part+=": "+message;
            parts.add(part);
        }
        return String.join(" <- ",parts);
    }
    static String redact(String message,Connection... known) {
        if(message==null) return "";
        String text=message;
        for(Connection c:known) {
            if(c==null) continue;
            if(c.url()!=null && !c.url().isBlank()) text=text.replace(c.url(),"[test-db]");
            if(c.password()!=null && !c.password().isBlank()) text=text.replace(c.password(),"[redacted]");
            if(c.user()!=null && !c.user().isBlank()) text=text.replace(c.user(),"[test-user]");
        }
        text=text.replaceAll("(?i)(password\\s*[=:]\\s*)\\S+","$1[redacted]").replaceAll("\\s+"," ").trim();
        return text.length()>300 ? text.substring(0,300)+"..." : text;
    }
    private static IllegalStateException rejected() { return new IllegalStateException("Test database verification failed; no fallback is permitted"); }
}
