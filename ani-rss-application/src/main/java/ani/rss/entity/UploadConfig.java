package ani.rss.entity;

import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;

/** OpenList copy settings. Event selection belongs to ServerChan only. */
@Data
@Accessors(chain = true)
public class UploadConfig implements Serializable {
    private Boolean enable;
    private Integer retry;
    private String comment;
    private Long sort;
    private String openListUploadHost;
    private String openListUploadApiKey;
    private String openListUploadPath;
    private String openListUploadOvaPath;
    private String openListUploadLocalPathPrefix;
    private String openListUploadLocalOpenListPathPrefix;
    private Boolean openListUploadNoOverwriteConfirmed;
}
