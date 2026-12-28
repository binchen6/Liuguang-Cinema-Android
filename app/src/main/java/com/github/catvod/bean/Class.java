package com.github.catvod.bean;

import com.google.gson.annotations.SerializedName;

/** Minimal CatVod Class bean shim. */
public class Class {
    @SerializedName("type_id") private String typeId;
    @SerializedName("type_name") private String typeName;
    @SerializedName("type_flag") private String typeFlag;
    public Class() {}
    public Class(String typeId) { this(typeId, typeId); }
    public Class(String typeId, String typeName) { this.typeId = typeId; this.typeName = typeName; }
    public Class(String typeId, String typeName, String typeFlag) { this(typeId, typeName); this.typeFlag = typeFlag; }
    public String getTypeId() { return typeId; }
    public String getTypeName() { return typeName; }
    public String getTypeFlag() { return typeFlag; }
    public void setTypeId(String v) { this.typeId = v; }
    public void setTypeName(String v) { this.typeName = v; }
    public void setTypeFlag(String v) { this.typeFlag = v; }
}
