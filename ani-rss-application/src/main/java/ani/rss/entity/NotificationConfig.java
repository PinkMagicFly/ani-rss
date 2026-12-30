package ani.rss.entity;

import ani.rss.enums.NotificationStatusEnum;
import ani.rss.enums.ServerChanTypeEnum;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.util.List;

@Data
@Accessors(chain = true)
@Schema(description = "通知配置")
public class NotificationConfig implements Serializable {
    /**
     * 启用
     */
    @Schema(description = "启用")
    private Boolean enable;

    /**
     * 重试次数
     */
    @Schema(description = "重试次数")
    private Integer retry;

    /**
     * 备注
     */
    @Schema(description = "备注")
    private String comment;

    /**
     * 通知模版
     */
    @Schema(description = "通知模版")
    private String notificationTemplate;

    /**
     * server酱类型：server酱和server酱3
     */
    @Schema(description = "server酱类型")
    private ServerChanTypeEnum serverChanType;
    /**
     * server酱 sendKey
     */
    @Schema(description = "server酱 sendKey")
    private String serverChanSendKey;
    /**
     * server酱3 apiUrl
     */
    @Schema(description = "server酱3 apiUrl")
    private String serverChan3ApiUrl;
    /**
     * server酱 标题事件
     */
    @Schema(description = "server酱 标题事件")
    private Boolean serverChanTitleAction;


    /**
     * 通知 状态
     */
    @Schema(description = "通知状态")
    private List<NotificationStatusEnum> statusList;

    /**
     * 顺序
     */
    @Schema(description = "顺序")
    private Long sort;

    public static NotificationConfig createNotificationConfig() {
        NotificationConfig notificationConfig = new NotificationConfig();

        notificationConfig
                .setEnable(false)
                .setRetry(3)
                .setSort(10L)
                .setNotificationTemplate("${notification}")
                .setComment("")
                .setStatusList(List.of(
                        NotificationStatusEnum.DOWNLOAD_START,
                        NotificationStatusEnum.OMIT,
                        NotificationStatusEnum.ERROR
                ));

        // server-chan
        notificationConfig
                .setServerChanType(ServerChanTypeEnum.SERVER_CHAN)
                .setServerChanSendKey("")
                .setServerChan3ApiUrl("")
                .setServerChanTitleAction(true);

        return notificationConfig;
    }


}
