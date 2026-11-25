package com.github.nekolr.peashooter.initializer;

import com.github.nekolr.peashooter.entity.domain.DataSource;
import com.github.nekolr.peashooter.job.datasource.DataSourceRssRefreshJobManager;
import com.github.nekolr.peashooter.service.IDataSourceService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
public class DataSourceRssRefreshJobInitializer {

    private final IDataSourceService dataSourceService;
    private final DataSourceRssRefreshJobManager jobManager;

    @EventListener(ApplicationReadyEvent.class)
    public void initDataSourceRssRefreshJobs() {
        List<DataSource> dataSourceList = dataSourceService.findAll();
        dataSourceList.stream()
                .filter(dataSource -> dataSource.getRefreshSeconds() != null && dataSource.getRefreshSeconds() > 0)
                .forEach(dataSource -> jobManager.addJob(dataSource.getId(), dataSource.getRefreshSeconds()));
    }
}
