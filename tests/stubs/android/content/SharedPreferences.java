package android.content;

import java.util.HashMap;
import java.util.Map;

/** JVM 单测用的 android.content.SharedPreferences 桩件（只实现 Store 用到的方法）。 */
public class SharedPreferences {

    private final Map<String, Boolean> bools = new HashMap<String, Boolean>();

    public boolean getBoolean(String key, boolean def) {
        Boolean v = bools.get(key);
        return v == null ? def : v.booleanValue();
    }

    public Editor edit() {
        return new Editor();
    }

    public class Editor {
        public Editor putBoolean(String key, boolean value) {
            bools.put(key, Boolean.valueOf(value));
            return this;
        }

        public boolean commit() {
            return true;
        }

        public void apply() {
            // 桩件：内存即最终状态
        }
    }
}