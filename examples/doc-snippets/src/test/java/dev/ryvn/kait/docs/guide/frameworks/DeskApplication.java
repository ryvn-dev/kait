package dev.ryvn.kait.docs.guide.frameworks;

import java.sql.Driver;
import javax.sql.DataSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/** An application on the Spring Framework that takes its connections from the two properties Spring Boot reads. */
@Configuration
@EnableTransactionManagement
class DeskApplication {
    /** The desk that is repaired, or the one that deletes the row. */
    static final String REPAIRED = "desk.repaired";

    @Bean
    DataSource database(Environment settings) throws ReflectiveOperationException {
        var driver = Class.forName(settings.getRequiredProperty("spring.datasource.driver-class-name"));
        return new SimpleDriverDataSource((Driver) driver.getDeclaredConstructor().newInstance(), settings.getRequiredProperty("spring.datasource.url"));
    }

    @Bean
    DataSourceTransactionManager transactions(DataSource database) {
        return new DataSourceTransactionManager(database);
    }

    @Bean
    BookingDesk desk(DataSource database, Environment settings) {
        var template = new JdbcTemplate(database);
        return settings.getRequiredProperty(REPAIRED, Boolean.class) ? new RepairedDesk(template) : new BookingDesk(template);
    }

    static AnnotationConfigApplicationContext run(String... arguments) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new SimpleCommandLinePropertySource(arguments));
        context.register(DeskApplication.class);
        context.refresh();
        return context;
    }
}
