CREATE TABLE users (
    id            BIGSERIAL PRIMARY KEY,
    email         VARCHAR(254) NOT NULL UNIQUE,
    password_hash VARCHAR(100) NOT NULL,
    role          VARCHAR(20)  NOT NULL CHECK (role IN ('CUSTOMER', 'ADMIN')),
    created_at    TIMESTAMPTZ  NOT NULL
);

CREATE TABLE products (
    id          BIGSERIAL PRIMARY KEY,
    sku         VARCHAR(64)   NOT NULL UNIQUE,
    name        VARCHAR(200)  NOT NULL,
    description VARCHAR(2000),
    price_cents BIGINT        NOT NULL CHECK (price_cents >= 0),
    active      BOOLEAN       NOT NULL,
    created_at  TIMESTAMPTZ   NOT NULL,
    updated_at  TIMESTAMPTZ   NOT NULL
);

-- Stock lives apart from catalog data: it changes on every order, products rarely change.
CREATE TABLE inventory (
    product_id         BIGINT      PRIMARY KEY REFERENCES products (id),
    -- Backstop against oversell; the application never relies on hitting it.
    available_quantity INT         NOT NULL CHECK (available_quantity >= 0),
    updated_at         TIMESTAMPTZ NOT NULL
);

CREATE TABLE orders (
    id              UUID        PRIMARY KEY,
    user_id         BIGINT      NOT NULL REFERENCES users (id),
    status          VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'CONFIRMED', 'CANCELLED')),
    total_cents     BIGINT      NOT NULL CHECK (total_cents >= 0),
    idempotency_key VARCHAR(100) NOT NULL,
    request_hash    VARCHAR(64) NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL,
    updated_at      TIMESTAMPTZ NOT NULL,
    -- Makes concurrent duplicate submissions impossible: exactly one insert can win.
    CONSTRAINT uq_orders_user_idempotency_key UNIQUE (user_id, idempotency_key)
);

CREATE INDEX idx_orders_user_created ON orders (user_id, created_at DESC);

CREATE TABLE order_items (
    id               BIGSERIAL PRIMARY KEY,
    order_id         UUID   NOT NULL REFERENCES orders (id),
    product_id       BIGINT NOT NULL REFERENCES products (id),
    quantity         INT    NOT NULL CHECK (quantity > 0),
    unit_price_cents BIGINT NOT NULL CHECK (unit_price_cents >= 0),
    CONSTRAINT uq_order_items_order_product UNIQUE (order_id, product_id)
);
