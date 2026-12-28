package ru.partsflow.platform.session.legacy;

import org.springframework.core.ConfigurableObjectInputStream;
import org.springframework.core.serializer.Deserializer;

import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectStreamClass;

/** Чтение атрибутов JDBC-сессии обеих выпущенных версий. */
public final class SessionAttributeDeserializer implements Deserializer<Object> {

    @Override
    public Object deserialize(InputStream source) throws IOException {
        try (var stream = new ConfigurableObjectInputStream(source, null) {
            @Override
            protected Class<?> resolveClass(ObjectStreamClass descriptor)
                    throws IOException, ClassNotFoundException {
                if (descriptor.getName().equals(ru.partsflow.platform.security.TenantAuthenticationToken.class.getName())
                        && descriptor.getSerialVersionUID() == TenantAuthenticationToken.serialVersionUID) {
                    return TenantAuthenticationToken.class;
                }
                return super.resolveClass(descriptor);
            }
        }) {
            return stream.readObject();
        } catch (ClassNotFoundException e) {
            throw new IOException("Неизвестный тип атрибута сессии", e);
        }
    }
}
