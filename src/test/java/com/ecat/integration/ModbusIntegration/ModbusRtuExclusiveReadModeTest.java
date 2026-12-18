package com.ecat.integration.ModbusIntegration;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;

import com.ecat.core.CommTrace.ResourceOwner;
import com.ecat.core.Integration.IntegrationManager;
import com.ecat.core.Integration.IntegrationRegistry;
import com.ecat.integration.ModbusIntegration.Sdk.ModbusSdkTimers;
import com.ecat.integration.SerialIntegration.ReadMode;
import com.ecat.integration.SerialIntegration.SerialIntegration;
import com.ecat.integration.SerialIntegration.SerialSourcePort;
import com.serotonin.modbus4j.ModbusMaster;

/**
 * RTU 口注册即独占（读模式声明契约）：{@code ModbusIntegration.convertToSerialInfo} 产出的
 * {@code SerialInfo} 必须带 {@link ReadMode#STREAM_EXCLUSIVE} 声明——serial 侧开口即独占
 * （读者 A 从头不存在），不再「先起后停」。
 *
 * <p>问题形态（声明缺位时）：serial 开口即起推模型读线程，Modbus 拿到口后才 pause；读线程
 * 被首批字节（正是 Modbus 首个应答）唤醒后丢弃本批再自退——每个会话首次事务白付一次
 * 超时重试（R1c 带时间戳证据：TX→RX 恒 ≈2055ms，其中 ≈2000ms 为白付的超时窗）。
 *
 * <p>判据走真 serial 侧端口观测：register → serial 建端口，端口读模式=构造期按注册声明
 * 定型——断言落点取 SerialSourcePort.readMode（端到端：声明缺位=端口仍推模式）。不反射
 * SerialInfo 本体：其 TcpConfig 字段描述符在 getDeclaredFields0 全量解析时需 integration-tcp
 * 在类路径（serial 对其 provided 不传递，modbus 测试类路径无此 jar——NoClassDefFoundError）；
 * SerialSourcePort 无 TcpConfig 型字段，反射安全。
 *
 * <p>真实 SerialIntegration 承载端口（"/dev/ttyRTU-EXCLUSIVE" 假口名，open 失败无害——
 * 同 ModbusRtuOwnerForwardingTest 形态），ModbusMasterFactory mock 静态拦截 master 创建
 * （声明契约不依赖真实 RTU 传输）。
 *
 * @author coffee
 */
public class ModbusRtuExclusiveReadModeTest {

    private static final String PORT = "/dev/ttyRTU-EXCLUSIVE";

    private ModbusIntegration modbusIntegration;
    private SerialIntegration serialIntegration;
    private AutoCloseable mockitoCloseable;
    private MockedStatic<ModbusMasterFactory> factoryMock;

    @Before
    public void setUp() throws Exception {
        mockitoCloseable = MockitoAnnotations.openMocks(this);
        // master 创建拦截：createSerialMaster 返回 mock（真实 RtuMaster 需真实串口流，声明契约不依赖）
        factoryMock = Mockito.mockStatic(ModbusMasterFactory.class);
        ModbusMaster mockMaster = mock(ModbusMaster.class);
        doNothing().when(mockMaster).init();
        when(mockMaster.isInitialized()).thenReturn(true);
        factoryMock.when(() -> ModbusMasterFactory.createSerialMaster(any(ModbusSerialInfo.class), any()))
                .thenReturn(mockMaster);

        serialIntegration = new SerialIntegration();

        modbusIntegration = new ModbusIntegration();
        IntegrationRegistry registry = mock(IntegrationRegistry.class);
        when(registry.getIntegration("integration-serial")).thenReturn(serialIntegration);
        IntegrationManager integrationManager = mock(IntegrationManager.class);
        Map<String, Object> config = new HashMap<>();
        config.put("max_waiters", 5);
        config.put("wait_timeout", 2000);
        when(integrationManager.loadConfig(any())).thenReturn(config);
        setSuperclassField(modbusIntegration, "integrationManager", integrationManager);
        setSuperclassField(modbusIntegration, "integrationRegistry", registry);
        modbusIntegration.onInit();
    }

    private static void setSuperclassField(Object target, String name, Object value) throws Exception {
        Field f = ModbusIntegration.class.getSuperclass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    @After
    public void tearDown() throws Exception {
        if (modbusIntegration != null) {
            modbusIntegration.onRelease();
        }
        ModbusIoPool.resetForTest();
        ModbusSdkTimers.resetForTest();
        if (factoryMock != null) {
            factoryMock.close();
        }
        mockitoCloseable.close();
    }

    /** RTU 注册必须声明 STREAM_EXCLUSIVE——serial 开口即独占，读者 A 从头不存在。 */
    @Test
    public void rtuRegistrationDeclaresStreamExclusiveReadMode() throws Exception {
        modbusIntegration.register(new ModbusSerialInfo(PORT, 9600, 8, 1, 0, 500, 1),
                ResourceOwner.device("com.ecat:integration-modbus", "entry-1", "dev-rtu-1"));

        // 声明的落点=serial 建的端口（构造期按注册声明定型）；端口表反射取（真侧观测）
        Field portsField = SerialIntegration.class.getDeclaredField("serialPorts");
        portsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, SerialSourcePort> ports = (Map<String, SerialSourcePort>) portsField.get(serialIntegration);
        SerialSourcePort port = ports.get(PORT);

        Field readMode = SerialSourcePort.class.getDeclaredField("readMode");
        readMode.setAccessible(true);
        assertEquals("RTU 注册必须声明 STREAM_EXCLUSIVE（现态缺声明=缺省推模式，"
                + "serial 开口起读线程抢先吞首个应答）",
                ReadMode.STREAM_EXCLUSIVE, readMode.get(port));
    }
}
