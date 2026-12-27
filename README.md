# SENE ADMIN

Aplicación Android del propietario de SENE.

## Dónde vive el código real (M30, auditoría 2026-12-27)

El código real de la app vive en la rama
`feature/guardian-damaged-products-readonly`. La rama `main` solo trae
documentos y flujos de compilación: compilar desde `main` NO da la app
actual. Antes de compilar o publicar, verificar que se está en la rama
del código real (o en una rama que salga de ella). No mover el código a
`main` sin decisión del dueño. Se mantiene compatibilidad con el
formato compartido de SENE VENTAS, sin modificar SERVER-SENE.

## Nota sobre google-services.json (B16, auditoría 2026-12-27)

La llave que trae `app/google-services.json` es la llave de cliente de
Firebase: identifica a la app ante Firebase, no es una llave privada de
servidor y no da acceso de administrador. Aun así, conviene
restringirla en Google/Firebase a esta app/paquete
(`com.sene.admin`) para que no se pueda usar desde otra app. No pegar
aquí ningún valor de esa llave.

## Requisitos base
- Inventario maestro independiente.
- Lectura y gestión de la carpeta INVENTARIO SENE compartida con SENE VENTAS.
- Clave común del propietario; una clave incorrecta nunca modifica ni elimina archivos.
- Importación de reportes de trabajadores, control de nómina y registros por perfil.
- Compatibilidad con los formatos existentes antes de habilitar escrituras nuevas.
