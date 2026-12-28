package com.alibaba.fastjson;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;

/** Minimal FastJSON TypeReference shim. */
public class TypeReference<T> {
    protected final Type type;
    protected TypeReference() {
        Type superClass = getClass().getGenericSuperclass();
        this.type = superClass instanceof ParameterizedType ? ((ParameterizedType) superClass).getActualTypeArguments()[0] : Object.class;
    }
    public Type getType() { return type; }
}
