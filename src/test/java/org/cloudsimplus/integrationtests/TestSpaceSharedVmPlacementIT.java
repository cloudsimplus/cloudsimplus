/*
 * CloudSim Plus: A modern, highly-extensible and easier-to-use Framework for
 * Modeling and Simulation of Cloud Computing Infrastructures and Services.
 * http://cloudsimplus.org
 *
 *     Copyright (C) 2015-2021 Universidade da Beira Interior (UBI, Portugal) and
 *     the Instituto Federal de Educação Ciência e Tecnologia do Tocantins (IFTO, Brazil).
 *
 *     This file is part of CloudSim Plus.
 *
 *     CloudSim Plus is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     CloudSim Plus is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with CloudSim Plus. If not, see <http://www.gnu.org/licenses/>.
 */
package org.cloudsimplus.integrationtests;

import org.cloudsimplus.brokers.DatacenterBroker;
import org.cloudsimplus.brokers.DatacenterBrokerSimple;
import org.cloudsimplus.cloudlets.Cloudlet;
import org.cloudsimplus.cloudlets.CloudletSimple;
import org.cloudsimplus.core.CloudSimPlus;
import org.cloudsimplus.datacenters.DatacenterSimple;
import org.cloudsimplus.hosts.Host;
import org.cloudsimplus.hosts.HostSimple;
import org.cloudsimplus.resources.CoreCapacity;
import org.cloudsimplus.schedulers.cloudlet.CloudletSchedulerSpaceShared;
import org.cloudsimplus.schedulers.cloudlet.CloudletSchedulerTimeShared;
import org.cloudsimplus.schedulers.vm.VmSchedulerTimeShared;
import org.cloudsimplus.vms.Vm;
import org.cloudsimplus.vms.VmSimple;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;

import static org.cloudsimplus.resources.Processor.freeCores;
import static org.junit.jupiter.api.Assertions.*;

/// Exercises exclusive core reuse and the four scheduling combinations in
/// [CloudSim section 3.2](https://arxiv.org/pdf/0903.2525).
@Timeout(10)
final class TestSpaceSharedVmPlacementIT {
    private final CloudSimPlus simulation = new CloudSimPlus();
    private final DatacenterBroker broker = new DatacenterBrokerSimple(simulation);
    private final Host host = HostSimple.of(65536, 100000, 1000000, new CoreCapacity(2, 1000));
    private final List<Vm> placed = new ArrayList<>();
    private int active;
    private int peak;
    private int failures;

    @ParameterizedTest
    @CsvSource({"2, 1", "1, 2"})
    void reusesExclusiveCoresAfterRemoval(final int cores, final int concurrency) {
        for (int i = 0; i < 4; i++) {
            submitVm(cores, 500, 1, 1000, false);
        }

        runScenario(concurrency, 4);
        assertEquals(4, placed.size());
        for (int i = 0; i < placed.size(); i++) {
            assertEquals(i, placed.get(i).getId());
            assertSame(placed.get(i), broker.getCloudletSubmittedList().get(i).getVm());
        }
        assertTrue(broker.getVmFailedList().isEmpty());
        assertTrue(broker.getCloudletWaitingList().isEmpty());
        for (int i = concurrency; i < placed.size(); i++) {
            assertTrue(placed.get(i).getStartTime() >= placed.get(i - concurrency).getFinishTime());
        }
    }

    @ParameterizedTest
    @CsvSource({"0, 5, 1", "2, -1, 1", "1, 5, 2"})
    void respectsRetryLimits(final int retries, final int delay, final int attempts) {
        broker.getVmCreation().setMaxRetries(retries).setRetryDelay(delay);
        submitVm(2, 500, 1, 4000, false);
        final Vm rejected = submitVm(2, 500, 1, 1000, false);
        rejected.listeners().addOnCreationFailure(info -> failures++);

        runScenario(1, 1);
        assertEquals(attempts, failures);
        assertTrue(rejected.isFailed());
        assertEquals(List.of(rejected), broker.getVmFailedList());
    }

    @Test
    void releasesOneCoreWhileAnotherVmIsStillBusy() {
        final Vm shortVm = submitVm(1, 500, 1, 1000, false);
        final Vm longVm = submitVm(1, 500, 1, 15000, false);
        final Vm waiting = submitVm(1, 500, 1, 1000, false);

        runScenario(2, 3);
        assertTrue(waiting.getStartTime() >= shortVm.getFinishTime());
        final List<Cloudlet> tasks = broker.getCloudletSubmittedList();
        assertSame(longVm, tasks.get(1).getVm());
        assertSame(waiting, tasks.get(2).getVm());
        assertTrue(tasks.get(2).getFinishTime() < tasks.get(1).getFinishTime());
    }

    @Test
    void releasesVmThatBecameIdleBeforeTheFirstRejection() {
        final Vm first = submitVm(2, 500, 1, 500, false);
        final Vm delayed = submitVm(2, 500, 1, 500, false);
        delayed.setSubmissionDelay(3);

        runScenario(1, 2);
        assertTrue(broker.getCloudletSubmittedList().getFirst().getFinishTime() < delayed.getSubmissionDelay());
        assertTrue(delayed.getStartTime() >= first.getFinishTime());
    }

    @Test
    void usesFallbackDatacenterBeforeWaitingForCores() {
        final Host other = HostSimple.of(new CoreCapacity(2, 1000));
        DatacenterSimple.of(simulation, List.of(other));
        final Vm first = submitVm(2, 500, 1, 500, false);
        final Vm second = submitVm(2, 500, 1, 500, false);

        runScenario(2, 2);
        assertNotSame(first.getHost(), second.getHost());
        assertTrue(second.getStartTime() < broker.getVmCreation().getRetryDelay());
        assertEquals(2, freeCores(other));
    }

    @Test
    void keepsIdleVmWhenDestructionIsExplicitlyDisabled() {
        broker.setVmDestructionDelay(DatacenterBroker.DEF_VM_DESTRUCTION_DELAY);
        submitVm(2, 500, 1, 500, false);
        final Vm rejected = submitVm(2, 500, 1, 500, false);

        runScenario(1, 1);
        assertEquals(List.of(rejected), broker.getVmFailedList());
    }

    @Test
    void waitsForDispatchedCloudletsWithDelayedSubmission() {
        final Vm first = submitVm(2, 500, 1, 500, false);
        final Cloudlet delayed = CloudletSimple.of(500, 1).setVm(first);
        delayed.setSubmissionDelay(6);
        broker.submitCloudlet(delayed);
        final Vm next = submitVm(2, 500, 1, 500, false);

        runScenario(1, 3);
        assertTrue(first.getFinishTime() >= delayed.getFinishTime());
        assertTrue(next.getStartTime() >= first.getFinishTime());
    }

    @Test
    void retriesAcrossIntervalsWithoutLettingImpossibleRequestsBlockWork() {
        broker.setVmDestructionDelay(1);
        submitVm(2, 500, 1, 3000, false);
        final Vm tooMany = submitVm(3, 500, 1, 1000, false);
        final Vm tooFast = submitVm(1, 1001, 1, 1000, false);
        final Vm feasible = submitVm(2, 500, 1, 1000, false);

        runScenario(1, 2);
        assertTrue(feasible.getStartTime() > broker.getVmCreation().getRetryDelay());
        assertEquals(List.of(tooMany, tooFast), broker.getVmFailedList());
        assertEquals(2, broker.getCloudletWaitingList().size());
        for (final var cloudlet : broker.getCloudletWaitingList()) {
            assertEquals(Cloudlet.Status.FAILED_RESOURCE_UNAVAILABLE, cloudlet.getStatus());
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void schedulesFourTasksPerVm(final boolean shareVms, final boolean shareTasks) {
        if (shareVms) {
            host.setVmScheduler(new VmSchedulerTimeShared());
        }
        for (int i = 0; i < 2; i++) {
            submitVm(2, 500, 4, 500, shareTasks);
        }

        runScenario(shareVms ? 2 : 1, 8);
        for (final var vm : placed) {
            final var tasks = broker.getCloudletSubmittedList().stream().filter(c -> c.getVm().equals(vm)).toList();
            final double firstFinish = tasks.stream().mapToDouble(Cloudlet::getFinishTime).min().orElseThrow();
            assertEquals(shareTasks ? 4 : 2, tasks.stream().filter(c -> c.getStartTime() < firstFinish).count());
        }
    }

    private Vm submitVm(final int cores, final int mips, final int tasks, final int length, final boolean shareTasks) {
        final Vm vm = VmSimple.of(new CoreCapacity(cores, mips));
        vm.setCloudletScheduler(shareTasks ? new CloudletSchedulerTimeShared() : new CloudletSchedulerSpaceShared());
        vm.listeners().addOnHostPlacement(info -> {
            placed.add(vm);
            peak = Math.max(peak, ++active);
            assertEquals(0, freeCores(vm.getHost()));
        });
        vm.listeners().addOnHostRemoval(info -> {
            active--;
            assertFalse(vm.isCreated());
            final Host releasedHost = info.getHost();
            if (!(releasedHost.getVmScheduler() instanceof VmSchedulerTimeShared)) {
                assertTrue(freeCores(releasedHost) >= cores);
            }
        });
        broker.submitVm(vm);
        for (int i = 0; i < tasks; i++) {
            broker.submitCloudlet(CloudletSimple.of(length, 1).setVm(vm));
        }
        return vm;
    }

    private void runScenario(final int concurrency, final int completed) {
        DatacenterSimple.of(simulation, List.of(host));
        simulation.start();

        assertEquals(concurrency, peak);
        assertEquals(completed, broker.getCloudletCreatedList().size());
        final List<Cloudlet> finished = broker.getCloudletFinishedList();
        assertEquals(completed, finished.size());
        assertEquals(completed, finished.stream().distinct().count());
        assertTrue(finished.stream().allMatch(c -> c.getStatus() == Cloudlet.Status.SUCCESS));
        assertTrue(placed.stream().allMatch(vm -> vm.isFinished() && !vm.isFailed()));
        assertEquals(placed, broker.getVmCreatedList());
        assertTrue(broker.getVmExecList().isEmpty());
        assertTrue(broker.getVmWaitingList().isEmpty());
        assertTrue(host.getVmList().isEmpty());
        assertTrue(simulation.clock() < 40);
        assertEquals(0, active);
        assertEquals(2, freeCores(host));
    }
}
