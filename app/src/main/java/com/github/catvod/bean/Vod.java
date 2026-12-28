package com.github.catvod.bean;

import com.google.gson.annotations.SerializedName;

/** Minimal CatVod Vod bean shim. */
public class Vod {
    @SerializedName("type_name") private String typeName;
    @SerializedName("vod_id") private String vodId;
    @SerializedName("vod_name") private String vodName;
    @SerializedName("vod_pic") private String vodPic;
    @SerializedName("vod_remarks") private String vodRemarks;
    @SerializedName("vod_year") private String vodYear;
    @SerializedName("vod_area") private String vodArea;
    @SerializedName("vod_actor") private String vodActor;
    @SerializedName("vod_director") private String vodDirector;
    @SerializedName("vod_content") private String vodContent;
    @SerializedName("vod_play_from") private String vodPlayFrom;
    @SerializedName("vod_play_url") private String vodPlayUrl;
    @SerializedName("vod_tag") private String vodTag;
    @SerializedName("action") private String action;

    public Vod() {}
    public Vod(String vodId, String vodName, String vodPic) { this(vodId, vodName, vodPic, ""); }
    public Vod(String vodId, String vodName, String vodPic, String vodRemarks) {
        this.vodId = vodId; this.vodName = vodName; this.vodPic = vodPic; this.vodRemarks = vodRemarks;
    }
    public Vod(String vodId, String vodName, String vodPic, String vodRemarks, String vodTag) {
        this(vodId, vodName, vodPic, vodRemarks); this.vodTag = vodTag;
    }
    public Vod(String vodId, String vodName, String vodPic, String vodRemarks, boolean folder) {
        this(vodId, vodName, vodPic, vodRemarks, folder ? "folder" : "file");
    }
    public void setTypeName(String v) { this.typeName = v; }
    public String getTypeName() { return typeName; }
    public void setVodId(String v) { this.vodId = v; }
    public String getVodId() { return vodId; }
    public void setVodName(String v) { this.vodName = v; }
    public String getVodName() { return vodName; }
    public void setVodPic(String v) { this.vodPic = v; }
    public String getVodPic() { return vodPic; }
    public void setVodRemarks(String v) { this.vodRemarks = v; }
    public String getVodRemarks() { return vodRemarks; }
    public void setVodYear(String v) { this.vodYear = v; }
    public String getVodYear() { return vodYear; }
    public void setVodArea(String v) { this.vodArea = v; }
    public String getVodArea() { return vodArea; }
    public void setVodActor(String v) { this.vodActor = v; }
    public String getVodActor() { return vodActor; }
    public void setVodDirector(String v) { this.vodDirector = v; }
    public String getVodDirector() { return vodDirector; }
    public void setVodContent(String v) { this.vodContent = v; }
    public String getVodContent() { return vodContent; }
    public void setVodPlayFrom(String v) { this.vodPlayFrom = v; }
    public String getVodPlayFrom() { return vodPlayFrom; }
    public void setVodPlayUrl(String v) { this.vodPlayUrl = v; }
    public String getVodPlayUrl() { return vodPlayUrl; }
    public void setVodTag(String v) { this.vodTag = v; }
    public String getVodTag() { return vodTag; }
    public void setAction(String v) { this.action = v; }
    public String getAction() { return action; }
}
