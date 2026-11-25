package com.github.nekolr.peashooter.rss.writer;

import com.github.nekolr.peashooter.util.FileUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Paths;

@Slf4j
@Component
public class RssWriterImpl implements RssWriter {

    @Override
    public void write(String xml, String filepath) {
        try {
            FileUtils.writeStringAtomically(Paths.get(filepath), xml);
        } catch (IOException e) {
            log.error("Error writing RSS file: {}", filepath, e);
            throw new RuntimeException(e);
        }
    }
}
