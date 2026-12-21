package com.dpw.fos.adapter.kafka;

import com.dpw.fos.application.AcceptanceService;
import com.dpw.fos.config.*;
import com.dpw.fos.contract.ContractValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.*;
import java.util.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.*;
import org.springframework.stereotype.Component;

/** Keep Boot's consumer factory, authentication, ack policy and error handling. */
@Component
public class KafkaBindings {
  private final ConcurrentKafkaListenerContainerFactory<String, byte[]> factory;
  private final ProducerFactory<String, byte[]> producers;
  private final Environment env;
  private final KafkaMessageLog log;
  private final EventListener handler;
  private final List<MessageListenerContainer> listeners = new ArrayList<>();

  public KafkaBindings(ConcurrentKafkaListenerContainerFactory<String, byte[]> factory,
      ProducerFactory<String, byte[]> producers, Environment env, KafkaMessageLog log,
      AcceptanceService service, ContractValidator validator, JdbcTemplate db, FosProperties fos,
      ObjectMapper json) {
    this.factory = factory;
    this.producers = producers;
    this.env = env;
    this.log = log;
    this.handler = new EventListener(service, validator, db, fos, json, log);
  }

  @PostConstruct
  void start() {
    if (!env.getProperty("fos.kafka.enabled", Boolean.class, false)) return;
    listen("yard", handler::yard);
    listen("operation", handler::operation);
  }

  private void listen(String name, AcknowledgingMessageListener<String, byte[]> consumer) {
    var container = factory.createContainer(env.getRequiredProperty("fos.kafka." + name + "-topic"));
    container.setBeanName("fos-" + name);
    container.setConcurrency(env.getProperty("spring.kafka.listener.concurrency", Integer.class, 1));
    var props = container.getContainerProperties();
    props.setGroupId(env.getRequiredProperty("spring.kafka.consumer.group-id"));
    var overrides = new Properties();
    overrides.setProperty("bootstrap.servers", env.getRequiredProperty("spring.kafka.bootstrap-servers"));
    overrides.setProperty("max.poll.records", env.getRequiredProperty("spring.kafka.consumer.max-poll-records"));
    props.setKafkaConsumerProperties(overrides);
    container.setupMessageListener(consumer);
    listeners.add(container);
    container.start();
  }

  @org.springframework.context.event.EventListener
  public synchronized void applySettings(ConfigUpdate change) {
    if (change.group().equals("Delivery")) handler.limits(change.fos());
    if (!change.group().equals("Kafka")) return;
    stop();
    log.useCluster(env.getRequiredProperty("fos.kafka.cluster-id"));
    producers.updateConfigs(Map.of("bootstrap.servers", env.getRequiredProperty("spring.kafka.bootstrap-servers")));
    producers.reset();
    start();
  }

  @PreDestroy
  synchronized void stop() {
    listeners.forEach(MessageListenerContainer::stop);
    listeners.clear();
  }
}
